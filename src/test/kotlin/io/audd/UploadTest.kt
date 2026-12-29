package io.audd

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** What arrives at a server when a file is sent, over real connections. */
class UploadTest {

    @TempDir
    lateinit var folder: File

    private class Upload(val head: String, val start: ByteArray, val received: Long) {
        val contentLength = Regex("(?im)^content-length: *(\\d+)").find(head)?.groupValues?.get(1)?.toLong()

        /** The content of the part `file`, for an upload that was kept completely. */
        fun file(): String {
            val body = String(start, Charsets.ISO_8859_1)
            val part = body.substring(body.indexOf("name=file").takeIf { it >= 0 } ?: body.indexOf("name=\"file\""))
            return part.substringAfter("\r\n\r\n").substringBefore("\r\n--")
        }
    }

    /** Receives uploads without keeping large ones in memory. [whenItBegins] runs after the first bytes of a body. */
    private class Server(private val whenItBegins: () -> Unit = {}) : AutoCloseable {
        private val socket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${socket.localPort}/"
        val uploads = CopyOnWriteArrayList<Upload>()

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) runCatching { socket.accept().use(::receive) }
            }
        }

        private fun receive(connection: Socket) {
            val input = connection.getInputStream()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { if (it < 0) return }.toChar())
            val length = Upload(head.toString(), ByteArray(0), 0).contentLength ?: Long.MAX_VALUE
            val start = ByteArrayOutputStream()
            val buffer = ByteArray(65536)
            var received = 0L
            while (received < length) {
                val n = input.read(buffer)
                if (n < 0) break
                if (received == 0L) whenItBegins()
                received += n
                if (start.size() < 100_000) start.write(buffer, 0, n)
            }
            if (received < length) return // cut off: a server doesn't answer that with 200
            uploads += Upload(head.toString(), start.toByteArray(), received)
            val answer = """{"status":"success","result":[]}"""
            connection.getOutputStream().write(
                "HTTP/1.1 200 OK\r\nContent-Length: ${answer.length}\r\nConnection: close\r\n\r\n$answer".toByteArray(),
            )
        }

        override fun close() = socket.close()
    }

    private fun largeFile(size: Long): File =
        // Almost nothing of it is really on the disk.
        File(folder, "show.wav").also { file -> RandomAccessFile(file, "rw").use { it.setLength(size) } }

    private suspend fun send(http: AudDHttp, server: Server, reopen: suspend () -> RequestPart): HttpResult {
        val part = reopen()
        return withTimeout(60_000) { http.postForm(server.url, part.data, part.file) }
    }

    @Test
    fun `a recording can be larger than the memory`(): Unit = runBlocking {
        val size = Runtime.getRuntime().maxMemory() + 100_000_000
        val file = largeFile(size)
        Server().use { server ->
            AudDHttp("test").use { http -> assertEquals(200, send(http, server, prepareSource(Source.FilePath(file))).httpStatus) }
            val upload = server.uploads.single()
            assertTrue(upload.received > size, "${upload.received} bytes arrived")
            assertEquals(upload.contentLength, upload.received)
        }
    }

    @Test
    fun `every source arrives whole with its length, also when it is sent again`(): Unit = runBlocking {
        val content = ByteArray(50_000) { ('a' + it % 26).code.toByte() }
        val file = File(folder, "my \"clip\".mp3").apply { writeBytes(content) }
        val sources = mapOf(
            "my %22clip%22.mp3" to Source.FilePath(file),
            "upload.bin" to Source.Bytes(content),
            "a.mp3" to Source.Stream(ByteArrayInputStream(content), "a.mp3"),
        )
        for ((name, source) in sources) {
            Server().use { server ->
                val reopen = prepareSource(source)
                AudDHttp("test").use { http -> repeat(2) { send(http, server, reopen) } }
                assertEquals(2, server.uploads.size)
                for (upload in server.uploads) {
                    assertArrayEquals(content, upload.file().toByteArray(Charsets.ISO_8859_1))
                    assertEquals(upload.contentLength, upload.received)
                    assertFalse("chunked" in upload.head.lowercase())
                    val body = String(upload.start, Charsets.ISO_8859_1)
                    assertTrue("filename=\"$name\"" in body, body.take(600))
                    assertTrue("Content-Type: application/octet-stream" in body, body.take(600))
                }
            }
        }
    }

    @Test
    fun `an empty file is sent empty`(): Unit = runBlocking {
        val file = File(folder, "empty.mp3").apply { writeBytes(ByteArray(0)) }
        Server().use { server ->
            AudDHttp("test").use { http -> send(http, server, prepareSource(Source.FilePath(file))) }
            assertEquals("", server.uploads.single().file())
        }
    }

    @Test
    fun `a file that says it is empty is read to its end`(): Unit = runBlocking {
        val file = File("/proc/version") // some file systems don't know the size before the file has been read
        assumeTrue(file.isFile && file.length() == 0L, "this system has no such file")
        Server().use { server ->
            AudDHttp("test").use { http -> send(http, server, prepareSource(Source.FilePath(file))) }
            assertEquals(file.readText(), server.uploads.single().file())
        }
    }

    @Test
    fun `a named pipe is read to its end`(): Unit = runBlocking {
        val pipe = File(folder, "pipe")
        val made = runCatching { ProcessBuilder("mkfifo", pipe.path).start().waitFor() }.getOrNull()
        assumeTrue(made == 0, "this system has no mkfifo")
        thread { pipe.writeText("from a pipe") }
        Server().use { server ->
            AudDHttp("test").use { http -> send(http, server, prepareSource(Source.FilePath(pipe))) }
            assertEquals("from a pipe", server.uploads.single().file())
        }
    }

    @Test
    fun `a file that grows is sent as it was at the start`(): Unit = runBlocking {
        val file = largeFile(50_000_000)
        Server { file.appendBytes(ByteArray(1_000_000)) }.use { server ->
            AudDHttp("test").use { http -> send(http, server, prepareSource(Source.FilePath(file))) }
            val upload = server.uploads.single()
            assertEquals(upload.contentLength, upload.received)
            assertTrue(upload.received in 50_000_000L..50_100_000L, "${upload.received}")
        }
    }

    @Test
    fun `a file that gets shorter is an error at once`(): Unit = runBlocking {
        val file = largeFile(50_000_000)
        Server { RandomAccessFile(file, "rw").use { it.setLength(1000) } }.use { server ->
            AudDHttp("test").use { http ->
                val error = runCatching { send(http, server, prepareSource(Source.FilePath(file))) }.exceptionOrNull()
                assertTrue(error is IOException, "got $error")
            }
        }
    }

    @Test
    fun `a file that is gone is an error before the request`(): Unit = runBlocking {
        val file = File(folder, "gone.mp3").apply { writeText("audio") }
        val reopen = prepareSource(Source.FilePath(file))
        file.delete()
        val error = runCatching { reopen() }.exceptionOrNull()
        assertTrue(error is IOException, "got $error")
    }

    @Test
    fun `a file that cannot be opened is an error before the request`(): Unit = runBlocking {
        val file = File(folder, "private.mp3").apply { writeText("audio") }
        assumeTrue(file.setReadable(false) && !file.canRead(), "this user can read every file")
        val error = runCatching { prepareSource(Source.FilePath(file))() }.exceptionOrNull()
        assertTrue(error is IOException, "got $error")
    }

    @Test
    fun `the file is closed after an upload that was cancelled`(): Unit = runBlocking {
        val handles = File("/proc/self/fd")
        assumeTrue(handles.isDirectory, "this system doesn't show the open files")
        val file = largeFile(300_000_000)
        fun open() = handles.listFiles().orEmpty().count { runCatching { it.canonicalPath }.getOrNull() == file.canonicalPath }
        Server { Thread.sleep(500) }.use { server ->
            AudDHttp("test").use { http ->
                val call = launch { runCatching { send(http, server, prepareSource(Source.FilePath(file))) } }
                delay(300)
                call.cancel()
                withTimeout(5_000) { call.join() }
                withTimeout(5_000) { while (open() > 0) delay(20) }
            }
        }
        assertEquals(0, open())
    }
}
