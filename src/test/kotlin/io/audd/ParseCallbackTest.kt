package io.audd

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * [parseCallback] with bodies of every shape: a field of the wrong type becomes
 * null and costs nothing else, and a body that isn't a callback is an
 * [AudDSerializationException], never another exception.
 */
class ParseCallbackTest {

    private fun match(body: String) = (parseCallback(body) as CallbackEvent.Match).match

    private fun notification(body: String) = (parseCallback(body) as CallbackEvent.Notification).notification

    @Test
    fun `a song from your own catalog has its audio_id`() {
        val song = match("""{"result":{"radio_id":7,"results":[{"audio_id":"42"}]}}""").song!!
        assertEquals(42L, song.audioId)
        assertFalse("audio_id" in song.extras)
    }

    @Test
    fun `fields of the wrong type become null and the song stays`() {
        val m = match(
            """{"result":{"radio_id":[7],"timestamp":{"a":1},"play_length":[1],"results":[1,null,"x",{"title":7,"score":"85"}]}}""",
        )
        assertNull(m.radioId)
        assertNull(m.timestamp)
        assertNull(m.playLength)
        assertEquals("7", m.song?.title)
        assertEquals(85, m.song?.score)
        assertEquals(emptyList<StreamCallbackSong>(), m.alternatives)
    }

    @Test
    fun `convertible fields of a match are converted`() {
        val m = match("""{"result":{"radio_id":"7","timestamp":5,"play_length":111.0,"results":[]}}""")
        assertEquals(7L, m.radioId)
        assertEquals("5", m.timestamp)
        assertEquals(111, m.playLength)
        assertNull(m.song)
    }

    @Test
    fun `results of the wrong kind are no songs`() {
        assertNull(match("""{"result":{"results":"x"}}""").song)
        assertNull(match("""{"result":{}}""").song)
    }

    @Test
    fun `a notification with fields of the wrong type keeps its message`() {
        val n = notification(
            """{"notification":{"radio_id":[3],"stream_running":[1],"notification_code":{"a":1},"notification_message":"can't connect"},"time":{"a":1}}""",
        )
        assertNull(n.radioId)
        assertNull(n.streamRunning)
        assertNull(n.notificationCode)
        assertNull(n.time)
        assertEquals("can't connect", n.notificationMessage)
    }

    @Test
    fun `the time of a notification can be text`() {
        assertEquals(1766358000, notification("""{"notification":{"radio_id":3},"time":"1766358000"}""").time)
        assertEquals(1766358000, notification("""{"notification":{"radio_id":3},"time":1766358000}""").time)
    }

    @Test
    fun `a notification of the wrong kind never hides a result`() {
        for (notification in listOf("null", "\"x\"", "[]", "[1]")) {
            assertEquals("T", match("""{"notification":$notification,"result":{"results":[{"title":"T"}]}}""").song?.title)
        }
    }

    @Test
    fun `what is not a callback is an AudDSerializationException`() {
        val bodies = listOf(
            "", "hello", "null", "7", "\"x\"", "[]", "{}", "a=1",
            "[".repeat(100_000), """{"a":""".repeat(50_000) + "1" + "}".repeat(50_000),
            """{"notification":null}""", """{"notification":[]}""", """{"notification":"x"}""",
            """{"result":null}""", """{"result":[]}""", """{"result":"x"}""",
        )
        for (body in bodies) {
            assertThrows(AudDSerializationException::class.java, { parseCallback(body) }, body.take(40))
            assertThrows(AudDSerializationException::class.java, { parseCallback(body.toByteArray()) }, body.take(40))
        }
    }
}
