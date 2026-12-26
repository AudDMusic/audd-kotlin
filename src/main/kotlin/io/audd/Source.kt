package io.audd

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.File
import java.io.InputStream

/**
 * What kind of audio source the caller is passing in.
 *
 * Use the sealed-class form so every recognize call site is exhaustive at the
 * type level and the SDK can produce a per-attempt re-opener that survives
 * retries on failed uploads.
 */
public sealed class Source {
    /** A publicly reachable URL — `http://` or `https://`. */
    public data class Url(val url: String) : Source()

    /**
     * A filesystem path. The file is opened fresh on each retry attempt, and
     * read while it's sent, so a long recording doesn't have to fit into memory.
     */
    public data class FilePath(val file: File) : Source() {
        /** A filesystem path given as a string, e.g. `Source.FilePath("/path/to/clip.mp3")`. */
        public constructor(path: String) : this(File(path))
    }

    /** Raw bytes already in memory. Each retry sends the same buffer. */
    public data class Bytes(val bytes: ByteArray) : Source() {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Bytes && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()
    }

    /**
     * A streaming source. If the stream supports `mark()`/`reset()` it'll be
     * reset between retries; otherwise a retry after the first attempt will
     * raise [IllegalStateException]. For non-resettable sources, prefer
     * [Bytes] (buffer the content yourself) or [FilePath].
     */
    public data class Stream(val stream: InputStream, val filename: String = "upload.bin") : Source()
}

/** A single prepared multipart payload — what the HTTP layer will actually send. */
internal data class RequestPart(
    /** Form fields other than the file part. */
    val data: Map<String, String>,
    /** File part, or null when sending a URL. */
    val file: FilePart?,
)

internal class FilePart(
    val filename: String,
    /** How many bytes [open] gives. */
    val size: Long,
    val contentType: String = "application/octet-stream",
    /** Opens the content at its beginning. */
    val open: () -> InputStream,
) {
    constructor(filename: String, bytes: ByteArray) : this(filename, bytes.size.toLong(), open = { bytes.inputStream() })
}

/**
 * Gives exactly the [left] bytes that the request's Content-Length promises: a
 * file that has grown is sent as it was, and one that has become shorter is an
 * error. Without that, the server would wait for the missing bytes.
 */
private class ExactInputStream(private val source: InputStream, private var left: Long) : InputStream() {
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (left == 0L) return -1
        val n = source.read(b, off, minOf(len.toLong(), left).toInt())
        if (n < 0) throw EOFException("The file became shorter while it was sent")
        left -= n
        return n
    }

    override fun close() = source.close()
}

private fun filePart(file: File): FilePart {
    val size = file.length()
    // The size of a pipe or a device isn't known before it has been read, and
    // some file systems say that it's 0.
    if (!file.isFile || size == 0L) return FilePart(file.name, file.readBytes())
    file.inputStream().close() // a file that can't be opened is an error before anything is sent
    return FilePart(file.name, size) { ExactInputStream(file.inputStream(), size) }
}

/**
 * Build a per-attempt re-opener for [source].
 *
 * The returned lambda yields a fresh [RequestPart] on each call, so retried
 * uploads aren't reading from an exhausted buffer/handle.
 */
internal fun prepareSource(source: Source): suspend () -> RequestPart {
    return when (source) {
        is Source.Url -> {
            val url = source.url
            require(url.startsWith("http://") || url.startsWith("https://")) {
                "URL must start with http:// or https:// — got: $url"
            }
            ;{ RequestPart(mapOf("url" to url), null) }
        }
        is Source.FilePath -> {
            val file = source.file
            require(file.exists()) { "File does not exist: ${file.path}" }
            ;{
                // Blocking I/O — keep it off the caller's dispatcher so a
                // recognize() call never stalls an event loop.
                withContext(Dispatchers.IO) { RequestPart(emptyMap(), filePart(file)) }
            }
        }
        is Source.Bytes -> {
            val bytes = source.bytes
            ;{ RequestPart(emptyMap(), FilePart("upload.bin", bytes)) }
        }
        is Source.Stream -> {
            val stream = source.stream
            val filename = source.filename
            // Buffer once on first call. If the stream is unseekable, the buffer
            // is reused on retries (safer than silently sending an empty body).
            var buffered: ByteArray? = null
            ;{
                if (buffered == null) {
                    // Draining the stream is blocking I/O — run it on the IO
                    // dispatcher rather than the caller's coroutine.
                    buffered = withContext(Dispatchers.IO) { stream.readBytes() }
                }
                RequestPart(emptyMap(), FilePart(filename, buffered!!))
            }
        }
    }
}
