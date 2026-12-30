package io.audd

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.ConnectException

class CustomCatalogTest {

    private class Sent(val url: String, val body: String, val limits: Set<Long?>)

    private val sent = mutableListOf<Sent>()

    /** A client whose requests all get this answer. */
    private fun audd(body: String, status: Int = 200, failure: IOException? = null): AudD {
        sent.clear()
        val engine = MockEngine { request ->
            val limits = request.getCapabilityOrNull(HttpTimeoutCapability)
            sent += Sent(
                request.url.toString(),
                String(request.body.toByteArray()),
                setOf(limits?.requestTimeoutMillis, limits?.socketTimeoutMillis),
            )
            if (failure != null) throw failure
            respond(body, HttpStatusCode.fromValue(status))
        }
        return AudD(apiToken = "t", backoffFactor = 0.0, engine = engine)
    }

    private fun success(result: String) = """{"status": "success", "result": $result}"""

    private fun failure(code: Int) = """{"status": "error", "error": {"error_code": $code, "error_message": "a reason"}}"""

    private val calls: Map<String, suspend (AudD) -> Unit> = mapOf(
        "add" to { it.customCatalog.add(7, Source.Bytes("audio".toByteArray())) },
        "list" to { it.customCatalog.list() },
        "delete" to { it.customCatalog.delete(7) },
    )

    @Test
    fun `list returns the songs`(): Unit = runBlocking {
        val songs = audd(
            success("""[{"audio_id": 7, "duration_ms": 238034, "added": "2026-12-30"}, {"audio_id": 5000000000, "duration_ms": 215102}]"""),
        ).customCatalog.list()
        assertEquals(listOf(CatalogSong(7, 238034), CatalogSong(5_000_000_000, 215102)), songs)
        assertEquals(mapOf("added" to JsonPrimitive("2026-12-30")), songs[0].extras)
        assertEquals("https://api.audd.io/list/", sent.single().url)
        assertTrue("audio_id" !in sent.single().body)
    }

    @Test
    fun `list never fails over an odd result`(): Unit = runBlocking {
        for (result in listOf("[]", "null", "\"nothing\"", "7", "{}")) {
            assertEquals(emptyList<CatalogSong>(), audd(success(result)).customCatalog.list(), result)
        }
        val odd = """[{"audio_id": "7", "duration_ms": "238034"}, "?", null, [], {"audio_id": 8, "duration_ms": {}}]"""
        assertEquals(listOf(CatalogSong(7, 238034), CatalogSong(8, null)), audd(success(odd)).customCatalog.list())
    }

    @Test
    fun `delete sends the ID`(): Unit = runBlocking {
        audd(success("null")).customCatalog.delete(5_000_000_000)
        assertEquals("https://api.audd.io/delete/", sent.single().url)
        assertTrue(Regex("audio_id.*?\r\n\r\n5000000000\r\n", RegexOption.DOT_MATCHES_ALL).containsMatchIn(sent.single().body))
    }

    @Test
    fun `list is sent again like every read, delete only if nothing was sent, and add never`(): Unit = runBlocking {
        val lost = IOException("connection reset")
        val none = ConnectException("connection refused")
        // after a 502, after a connection that was lost later, and without a connection
        val expected = mapOf("add" to listOf(1, 1, 1), "list" to listOf(3, 3, 3), "delete" to listOf(1, 1, 3))
        for ((name, call) in calls) {
            val counts = mutableListOf<Int>()
            assertThrows<AudDServerException>(name) { call(audd("<html></html>", status = 502)) }
            counts += sent.size
            for (failure in listOf(lost, none)) {
                assertThrows<AudDConnectionException>(name) { call(audd("", failure = failure)) }
                counts += sent.size
            }
            assertEquals(expected[name], counts, name)
        }
    }

    @Test
    fun `every method says that the account has no access`(): Unit = runBlocking {
        for ((name, call) in calls) {
            val error = assertThrows<AudDCustomCatalogAccessException>(name) { call(audd(failure(905))) }
            assertEquals(905, error.errorCode)
            assertTrue("Using a custom catalog requires" in error.serverMessage && "api@audd.io" in error.serverMessage, name)
        }
    }

    @Test
    fun `a file that is too large, and too many uploads at once`(): Unit = runBlocking {
        val error = assertThrows<AudDInvalidAudioException> { calls.getValue("add")(audd("<html>413</html>", status = 413)) }
        assertEquals(413, error.httpStatus)
        assertTrue(Regex("too large.*URL").containsMatchIn(error.serverMessage))
        assertThrows<AudDRateLimitException> { calls.getValue("add")(audd(failure(614))) }
    }

    /** The API can take a minute to answer, and an upload also has to get there. */
    @Test
    fun `the time limits are above the one of the API`(): Unit = runBlocking {
        val limits = calls.mapValues { (_, call) ->
            call(audd(success("null")))
            sent.single().limits.single()
        }
        assertEquals(mapOf("add" to 300_000L, "list" to 90_000L, "delete" to 90_000L), limits)
    }

    @Test
    fun `recognize takes the first of several matches, which all=true asks for`(): Unit = runBlocking {
        val matches = """[{"score": 100, "timecode": "01:03", "audio_id": 51885}, {"score": 90, "audio_id": 7}]"""
        val all = mapOf("all" to "true")
        val first = audd(success(matches)).recognize(Source.Url("https://x.mp3"), extraParameters = all)
        assertEquals(51885L, first?.audioId)
        assertEquals("01:03", first?.timecode)
        assertNull(audd(success("[]")).recognize(Source.Url("https://x.mp3"), extraParameters = all))
    }
}
