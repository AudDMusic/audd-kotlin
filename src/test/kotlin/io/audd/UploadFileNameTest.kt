package io.audd

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

class UploadFileNameTest {

    @Test
    fun `a file name stays inside its quotation marks`(): Unit = runBlocking {
        var sent = ""
        val mock = MockEngine { request ->
            sent = String(request.body.toByteArray(), Charsets.UTF_8)
            respond("""{"status":"success","result":null}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        AudD(apiToken = "test", engine = mock).use { audd ->
            audd.recognize(Source.Stream(ByteArrayInputStream("audio".toByteArray()), "a \"b\"\r\nX: 1\n.mp3"))
        }
        assertTrue("filename=\"a %22b%22%0D%0AX: 1%0A.mp3\"\r\n" in sent, sent)
    }
}
