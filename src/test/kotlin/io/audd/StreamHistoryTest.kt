package io.audd

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.time.Instant
import java.time.temporal.ChronoUnit

// The answers of the API's documentation. The first play has a second candidate here.
private const val PLAY_1 = """{"play_id": "pl_47960ecf3bd0259a", "start_time": 1797762703, "radio_id": 7,
    "timestamp": "2026-12-20 10:31:43", "play_length": 111, "results": [
    {"score": 100, "artist": "Alan Walker, A${'$'}AP Rocky", "title": "Live Fast (PUBGM)", "album": "Live Fast (PUBGM)",
     "release_date": "2019-07-25", "label": "MER Recordings", "timecode": "00:42", "song_link": "https://lis.tn/LiveFastPUBGM"},
    {"score": 80, "artist": "Somebody Else", "title": "Live Fast (Cover)", "timecode": "00:42"}]}"""
private const val PLAY_2 = """{"play_id": "pl_1c05a7e2f4b8d913", "start_time": 1797762962, "radio_id": 8,
    "timestamp": "2026-12-20 10:36:02", "play_length": null, "results": [
    {"score": 87, "artist": "Alan Walker, A${'$'}AP Rocky", "title": "Live Fast (PUBGM)", "album": "Live Fast (PUBGM)",
     "release_date": "2019-07-25", "label": "MER Recordings", "timecode": "00:09", "song_link": "https://lis.tn/LiveFastPUBGM",
     "isrc": "NOG841903010", "upc": "886447859193"}]}"""
private const val PLAY_3 = """{"play_id": "pl_5e21bb07c96f3a48", "start_time": 1797763215, "radio_id": 7,
    "timestamp": "2026-12-20 10:40:15", "play_length": 187, "results": [{"score": 100, "timecode": "00:31", "audio_id": 146}]}"""
private const val ROWS = """{"rows": [
    {"radio_id": 7, "date": "2026-12-20", "artist": "Alan Walker, A${'$'}AP Rocky", "title": "Live Fast (PUBGM)",
     "album": "Live Fast (PUBGM)", "label": "MER Recordings", "isrc": "", "upc": "", "plays": 14, "play_length": 1554},
    {"radio_id": 7, "date": "2026-12-20", "artist": "", "title": "", "album": "", "label": "", "isrc": "", "upc": "",
     "audio_id": 146, "plays": 2, "play_length": 374},
    {"radio_id": 8, "date": "2026-12-20", "artist": "Alan Walker, A${'$'}AP Rocky", "title": "Live Fast (PUBGM)",
     "album": "Live Fast (PUBGM)", "label": "MER Recordings", "isrc": "NOG841903010", "upc": "886447859193",
     "plays": 3, "play_length": 0}]}"""
private val CSV = "radio_id,date,artist,title,album,label,isrc,upc,audio_id,plays,play_length\r\n7,2026-12-20,Björk,,,,,,,14,1554\r\n"
    .toByteArray()
private const val HTML = "<html>Sign in to this network</html>"

private typealias Answer = suspend MockRequestHandleScope.() -> HttpResponseData

private fun answer(
    body: ByteArray,
    type: String?,
    disposition: String? = null,
    status: HttpStatusCode = HttpStatusCode.OK,
): Answer = {
    respond(
        body,
        status,
        Headers.build {
            append("x-request-id", "req-1")
            if (type != null) append(HttpHeaders.ContentType, type)
            if (disposition != null) append(HttpHeaders.ContentDisposition, disposition)
        },
    )
}

private fun json(body: String, status: HttpStatusCode = HttpStatusCode.OK): Answer =
    answer(body.toByteArray(), "application/json; charset=utf-8", status = status)

private fun success(result: String): Answer = json("""{"status": "success", "result": $result}""")

private fun apiError(code: Int, message: String = "", status: HttpStatusCode = HttpStatusCode.OK): Answer =
    json("""{"status": "error", "error": {"error_code": $code, "error_message": "$message"}}""", status)

private fun page(vararg plays: String, next: String? = null): Answer =
    success("""{"plays": [${plays.joinToString()}], "next_cursor": ${next?.let { "\"$it\"" }}}""")

private fun csv(disposition: String? = null): Answer = answer(CSV, "text/csv; charset=utf-8", disposition)

/** One request that the fake server got. */
private class Sent(request: HttpRequestData, body: String) {
    private val form = FIELD.findAll(body).groupBy({ it.groupValues[1] }, { it.groupValues[2] }).mapValues { it.value.joinToString(" and ") }
    val target = "${request.method.value} ${request.url}"
    val token = form["api_token"]
    val fields = form - "api_token"
    val limits = request.getCapabilityOrNull(HttpTimeoutCapability).let { listOf(it?.requestTimeoutMillis, it?.socketTimeoutMillis) }

    private companion object {
        val FIELD = Regex("name=\"?([^\"\r\n]+)\"?(?:\r\n[^\r\n]+)*\r\n\r\n(.*?)\r\n--", RegexOption.DOT_MATCHES_ALL)
    }
}

/** A server that gives these answers one after another, and keeps what it got. */
private class FakeApi(vararg answers: Answer) {
    private val left = answers.iterator()
    val sent = mutableListOf<Sent>()
    val asked: List<Map<String, String>> get() = sent.map { it.fields }

    val engine = MockEngine { request ->
        sent += Sent(request, String(request.body.toByteArray()))
        check(left.hasNext()) { "request ${sent.size} wasn't expected: ${asked.last()}" }
        val answer = left.next()
        answer()
    }
    val audd = AudD(apiToken = "t", backoffFactor = 0.0, engine = engine)
    val streams: Streams = audd.streams

    /** The same server, for streams with a clock of their own. */
    fun streamsAt(now: () -> Instant) = Streams(
        AudDHttp("t", engine = engine),
        RetryPolicy(RetryClass.READ),
        RetryPolicy(RetryClass.MUTATING),
        now = now,
    ) { "t" }
}

/** Stored plays and airplay reports: what the API is asked, and what its answers become. */
class StreamHistoryTest {

    private val start = Instant.parse("2026-12-20T00:00:00Z")
    private val end = Instant.parse("2026-12-21T00:00:00Z")
    private val times = mapOf("from_time" to "1797724800", "to_time" to "1797811200")

    private fun Instant.plusDays(days: Long) = plus(days, ChronoUnit.DAYS)

    private suspend fun callAll(streams: Streams) {
        streams.plays().collect()
        streams.playsPage()
        streams.report(start, end)
        streams.reportFile(start, end, "csv")
    }

    // ---- What is asked ----

    @Test
    fun `every parameter is sent, for one stream and for a list`(): Unit = runBlocking {
        val extra = mapOf("new" to "1")
        val answers = arrayOf(page(), page(), success(ROWS), csv())
        val api = FakeApi(*answers, *answers, *answers)

        api.streams.plays(7, start, end, "desc", 5, extra).collect()
        api.streams.playsPage(7, start, end, "desc", 5, "abc", extra)
        api.streams.report(start, end, 7, "song", "Europe/Berlin", extra)
        api.streams.reportFile(start, end, "csv", 7, "song", "Europe/Berlin", extra)

        api.streams.plays(listOf(7), start, end, "desc", 5, extra).collect()
        api.streams.playsPage(listOf(7), start, end, "desc", 5, "abc", extra)
        api.streams.report(start, end, listOf(7), "song", "Europe/Berlin", extra)
        api.streams.reportFile(start, end, "csv", listOf(7), "song", "Europe/Berlin", extra)

        api.streams.plays(radioIds = listOf(7, 8), fromTime = start, toTime = end).collect()
        api.streams.playsPage(radioIds = setOf(7L, 8L))
        api.streams.report(start, end, radioIds = 7L..8L)
        api.streams.reportFile(start, end, format = "xlsx", radioIds = listOf(7, 8))

        val plays = times + mapOf("radio_id" to "7", "order" to "desc", "limit" to "5", "new" to "1")
        val report = times + mapOf("radio_id" to "7", "group_by" to "song", "timezone" to "Europe/Berlin", "new" to "1")
        val one = listOf(plays, plays + ("cursor" to "abc"), report, report + ("format" to "csv"))
        assertEquals(one, api.asked.subList(0, 4))
        assertEquals(one, api.asked.subList(4, 8))
        assertEquals(
            listOf(
                times + mapOf("radio_id" to "7,8", "order" to "asc", "limit" to "100"),
                mapOf("radio_id" to "7,8"),
                times + ("radio_id" to "7,8"),
                times + mapOf("radio_id" to "7,8", "format" to "xlsx"),
            ),
            api.asked.subList(8, 12),
        )
        val methods = listOf("getStreamPlays", "getStreamPlays", "getStreamReport", "getStreamReport")
        assertEquals(methods.map { "POST https://api.audd.io/$it/" }, api.sent.take(4).map { it.target })
        assertEquals(setOf("t"), api.sent.map { it.token }.toSet())
    }

    @Test
    fun `nothing is sent that you didn't give`(): Unit = runBlocking {
        val api = FakeApi(page(), page(), success(ROWS), csv(), page(), page())
        callAll(api.streams)
        api.streams.playsPage(cursor = "abc")
        api.streams.plays(toTime = end).collect()
        assertEquals(
            listOf(
                mapOf("order" to "asc", "limit" to "100"),
                emptyMap<String, String>(),
                times,
                times + ("format" to "csv"),
                mapOf("cursor" to "abc"),
                mapOf("to_time" to "1797811200", "order" to "asc", "limit" to "100"),
            ),
            api.asked,
        )
    }

    @Test
    fun `times are sent as whole seconds, rounded down`(): Unit = runBlocking {
        val api = FakeApi(page(), page(), success(ROWS), csv())
        val from = Instant.ofEpochMilli(-1_500)
        val to = Instant.ofEpochMilli(1_999)
        api.streams.plays(fromTime = from, toTime = to).collect()
        api.streams.playsPage(fromTime = from, toTime = to)
        api.streams.report(from, to)
        api.streams.reportFile(from, to, "csv")
        assertEquals(List(4) { "-2" to "1" }, api.asked.map { it["from_time"] to it["to_time"] })
    }

    @Test
    fun `an empty list of streams is refused, because it would mean all of them`(): Unit = runBlocking {
        val api = FakeApi()
        val none = emptyList<Long>()
        val calls = listOf<suspend () -> Any>(
            { api.streams.plays(none) }, // when it's called, and not when it's collected
            { api.streams.playsPage(none) },
            { api.streams.report(start, end, none) },
            { api.streams.reportFile(start, end, "csv", none) },
        )
        for (call in calls) {
            val error = assertThrows<IllegalArgumentException> { call() }
            assertTrue("radioIds is empty" in error.message!!, error.message)
        }
        assertEquals(0, api.sent.size)
    }

    /** None of these flows may be collected: each would be thousands of requests. */
    @Test
    fun `plays refuses a range of more than 100 years`() {
        val api = FakeApi()
        val ranges = listOf(
            start to Instant.ofEpochSecond(end.toEpochMilli()), // milliseconds read as seconds
            start to start.plusDays(36_525).plusSeconds(1),
            Instant.parse("1900-01-01T00:00:00Z") to null, // until now
        )
        for ((from, to) in ranges) {
            val error = assertThrows<IllegalArgumentException> { api.streams.plays(fromTime = from, toTime = to) }
            assertTrue("more than 100 years" in error.message!!, error.message)
            assertTrue("leave out toTime" in error.message!!, error.message)
        }
        api.streams.plays(fromTime = start, toTime = start.plusDays(36_525))
        assertEquals(0, api.sent.size)
    }

    @Test
    fun `typed parameters win over extra ones`(): Unit = runBlocking {
        val extra = mapOf("new" to "1", "radio_id" to "9", "limit" to "5", "timezone" to "Asia/Tokyo", "format" to "json")
        val api = FakeApi(page(PLAY_1, next = "abc"), page(PLAY_2), page(), success(ROWS), csv())
        assertEquals(2, api.streams.plays(radioId = 7, extraParameters = extra - "timezone" - "format").toList().size)
        api.streams.playsPage(radioId = 7, extraParameters = extra - "timezone" - "format")
        api.streams.report(start, end, timezone = "Europe/Berlin", extraParameters = extra - "limit")
        api.streams.reportFile(start, end, "csv", timezone = "Europe/Berlin", extraParameters = extra - "limit")
        val report = times + mapOf("new" to "1", "radio_id" to "9", "timezone" to "Europe/Berlin", "format" to "json")
        assertEquals(
            listOf(
                mapOf("new" to "1", "radio_id" to "7", "order" to "asc", "limit" to "100"),
                mapOf("new" to "1", "cursor" to "abc", "limit" to "100"),
                mapOf("new" to "1", "radio_id" to "7", "limit" to "5"),
                report,
                report + ("format" to "csv"),
            ),
            api.asked,
        )
    }

    @Test
    fun `plays leaves out what the cursor stands for, and a page sends what you give`(): Unit = runBlocking {
        val extra = mapOf("new" to "1", "radio_id" to "9", "from_time" to "5", "to_time" to "6", "order" to "desc")
        val api = FakeApi(page(PLAY_1, next = "one"), page(PLAY_2, next = "two"), page(PLAY_3), page())
        assertEquals(3, api.streams.plays(extraParameters = extra).toList().size)
        api.streams.playsPage(cursor = "abc", extraParameters = extra)
        assertEquals(
            listOf(
                extra + mapOf("order" to "asc", "limit" to "100"),
                mapOf("new" to "1", "cursor" to "one", "limit" to "100"),
                mapOf("new" to "1", "cursor" to "two", "limit" to "100"),
                extra + ("cursor" to "abc"),
            ),
            api.asked,
        )
    }

    // ---- The plays ----

    @Test
    fun `a page has typed plays and the cursor of the next page`(): Unit = runBlocking {
        val page = FakeApi(page(PLAY_1, PLAY_2, PLAY_3, next = "abc")).streams.playsPage()
        assertEquals("abc", page.nextCursor)
        assertEquals(3, page.plays.size)

        val first = page.plays[0]
        assertEquals("pl_47960ecf3bd0259a", first.playId)
        assertEquals(1797762703L, first.startTime)
        assertEquals(7L, first.radioId)
        assertEquals("2026-12-20 10:31:43", first.timestamp)
        assertEquals(111, first.playLength)
        assertEquals("Alan Walker, A\$AP Rocky", first.song.artist)
        assertEquals("Live Fast (PUBGM)", first.song.title)
        assertEquals("2019-07-25", first.song.releaseDate)
        assertEquals("https://lis.tn/LiveFastPUBGM", first.song.songLink)
        assertEquals(listOf("Live Fast (Cover)"), first.alternatives.map { it.title })

        val second = page.plays[1]
        assertNull(second.playLength)
        assertEquals("NOG841903010", second.song.isrc)
        assertEquals("886447859193", second.song.upc)
        assertTrue(second.alternatives.isEmpty())

        val third = page.plays[2]
        assertEquals(146L, third.song.audioId)
        assertNull(third.song.artist)
    }

    @Test
    fun `a play has the same match as its callback`(): Unit = runBlocking {
        val play = FakeApi(page(PLAY_1)).streams.playsPage().plays.single()
        val raw = auddJson.parseToJsonElement(PLAY_1).jsonObject
        val callback = parseCallback(JsonObject(mapOf("result" to JsonObject(raw - "play_id" - "start_time"))))
        assertEquals((callback as CallbackEvent.Match).match, play.match)
        assertEquals(emptyMap<String, JsonElement>(), play.extras)
        assertEquals(JsonPrimitive("00:42"), play.song.extras["timecode"])
        assertEquals(raw, play.rawResponse)
    }

    @Test
    fun `plays goes through all pages and asks for each one when it's needed`(): Unit = runBlocking {
        val api = FakeApi(page(PLAY_1, PLAY_2, next = "one"), page(next = "two"), page(PLAY_3))
        val radioIds = mutableListOf(7L, 8L)
        val extra = mutableMapOf("new" to "1")
        val plays = api.streams.plays(radioIds, start, end, pageSize = 2, extraParameters = extra)
        radioIds.clear() // the flow has its own copy of the parameters
        extra.clear()
        assertEquals(0, api.sent.size)

        val requestsForEachPlay = plays.map { it.playId to api.sent.size }.toList()
        assertEquals(listOf("pl_47960ecf3bd0259a" to 1, "pl_1c05a7e2f4b8d913" to 1, "pl_5e21bb07c96f3a48" to 3), requestsForEachPlay)
        assertEquals(
            listOf(
                times + mapOf("radio_id" to "7,8", "order" to "asc", "limit" to "2", "new" to "1"),
                mapOf("cursor" to "one", "limit" to "2", "new" to "1"),
                mapOf("cursor" to "two", "limit" to "2", "new" to "1"),
            ),
            api.asked,
        )
    }

    @Test
    fun `reading some of the plays sends no more requests than needed, and each time from the beginning`(): Unit = runBlocking {
        val first = page(PLAY_1, PLAY_2, next = "one")
        val api = FakeApi(first, first, first, page(PLAY_3))
        val plays = api.streams.plays()
        assertEquals("pl_47960ecf3bd0259a", plays.first().playId)
        assertEquals(1, api.sent.size)
        assertEquals(2, plays.take(2).toList().size)
        assertEquals(2, api.sent.size)
        assertEquals(3, plays.toList().size)
        assertEquals(listOf(null, null, null, "one"), api.asked.map { it["cursor"] })
    }

    @Test
    fun `the last page has null, an empty text or nothing as its cursor`(): Unit = runBlocking {
        val api = FakeApi(page(PLAY_1), page(PLAY_1, next = ""), success("""{"plays": [$PLAY_1]}"""))
        repeat(3) { assertEquals(1, api.streams.plays().toList().size) }
        assertEquals(3, api.sent.size)
    }

    /** Which parts a range is asked for in, in seconds after its start. The clock stands at the end of the range. */
    private fun parts(seconds: Long, withEnd: Boolean, order: String): List<Pair<Long?, Long?>> = runBlocking {
        val api = FakeApi(page(), page(), page(), page())
        val now = start.plusSeconds(seconds)
        api.streamsAt { now }.plays(fromTime = start, toTime = if (withEnd) now else null, order = order).collect()
        assertEquals(setOf(order), api.asked.map { it["order"] }.toSet())
        fun offset(time: String?) = time?.let { it.toLong() - start.epochSecond }
        api.asked.map { offset(it["from_time"]) to offset(it["to_time"]) }
    }

    @Test
    fun `a range of more than 91 days is asked for in parts of 90 days`() {
        val day = 86_400L
        val cuts = mapOf(
            90 * day + 5 to emptyList<Long>(),
            91 * day to emptyList<Long>(),
            91 * day + 1 to listOf(90 * day),
            180 * day + 5 to listOf(90 * day),
            181 * day to listOf(90 * day),
            181 * day + 1 to listOf(90 * day, 180 * day),
        )
        for ((length, borders) in cuts) for (withEnd in listOf(true, false)) {
            // Without an end, the newest part has none either: the server knows what time it is.
            val parts = (listOf(0L) + borders).zip(borders + if (withEnd) length else null)
            assertEquals(parts, parts(length, withEnd, "asc"), "$length s, oldest first")
            assertEquals(parts.reversed(), parts(length, withEnd, "desc"), "$length s, newest first")
        }
    }

    @Test
    fun `each part is read to its last page before the next one`(): Unit = runBlocking {
        val api = FakeApi(page(PLAY_1, next = "one"), page(next = "two"), page(), page(PLAY_2, next = "three"), page(PLAY_3))
        val plays = api.streams.plays(radioId = 7, fromTime = start, toTime = start.plusDays(100), pageSize = 10)
        assertEquals(listOf("pl_47960ecf3bd0259a", "pl_1c05a7e2f4b8d913", "pl_5e21bb07c96f3a48"), plays.map { it.playId }.toList())
        val part = mapOf("radio_id" to "7", "order" to "asc", "limit" to "10")
        val border = start.plusDays(90).epochSecond.toString()
        assertEquals(
            listOf(
                part + mapOf("from_time" to "1797724800", "to_time" to border),
                mapOf("cursor" to "one", "limit" to "10"),
                mapOf("cursor" to "two", "limit" to "10"),
                part + mapOf("from_time" to border, "to_time" to start.plusDays(100).epochSecond.toString()),
                mapOf("cursor" to "three", "limit" to "10"),
            ),
            api.asked,
        )
    }

    @Test
    fun `without an end, the range goes on until the flow is collected`(): Unit = runBlocking {
        val api = FakeApi(page(), page(), page())
        var now = start.plusDays(91)
        val plays = api.streamsAt { now }.plays(fromTime = start)
        plays.collect()
        now = now.plusSeconds(1)
        plays.collect()
        assertEquals(listOf(null, start.plusDays(90).epochSecond.toString(), null), api.asked.map { it["to_time"] })
    }

    @Test
    fun `an error on a later page comes after the plays before it`(): Unit = runBlocking {
        val api = FakeApi(page(PLAY_1, next = "one"), apiError(900))
        val read = mutableListOf<StreamPlay>()
        assertThrows<AudDAuthenticationException> { api.streams.plays().collect { read += it } }
        assertEquals(1, read.size)
        assertEquals(2, api.sent.size)
    }

    @Test
    fun `each page is asked for with the current token`(): Unit = runBlocking {
        val api = FakeApi(page(PLAY_1, next = "one"), page(PLAY_2))
        api.streams.plays().collect { api.audd.setApiToken("new") }
        assertEquals(listOf("t", "new"), api.sent.map { it.token })
    }

    // ---- The report ----

    @Test
    fun `a report has typed rows`(): Unit = runBlocking {
        val rows = FakeApi(success(ROWS)).streams.report(start, end)
        assertEquals(3, rows.size)
        val first = rows[0]
        assertEquals(7L, first.radioId)
        assertEquals("2026-12-20", first.date)
        assertEquals("Alan Walker, A\$AP Rocky", first.artist)
        assertEquals("Live Fast (PUBGM)", first.title)
        assertEquals("Live Fast (PUBGM)", first.album)
        assertEquals("MER Recordings", first.label)
        assertEquals(listOf("", ""), listOf(first.isrc, first.upc))
        assertNull(first.audioId)
        assertEquals(14, first.plays)
        assertEquals(1554L, first.playLength)
        assertEquals(146L, rows[1].audioId)
        assertEquals(listOf("NOG841903010", "886447859193"), listOf(rows[2].isrc, rows[2].upc))
        assertEquals(List(3) { emptyMap<String, JsonElement>() }, rows.map { it.extras })
    }

    @Test
    fun `a report file has the bytes and the name that the API sent`(): Unit = runBlocking {
        val xlsx = byteArrayOf(0x50, 0x4B, 3, 4, -1, 0, 13, 10) // no text
        val type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        val name = "audd-airplay-20261201-20261231.xlsx"
        val api = FakeApi(answer(xlsx, type, "attachment; filename=\"$name\""), csv())
        val file = api.streams.reportFile(start, end, "xlsx")
        assertArrayEquals(xlsx, file.content)
        assertEquals(name, file.filename)
        assertEquals("StreamReportFile(filename=$name, 8 bytes)", file.toString())
        assertArrayEquals(CSV, api.streams.reportFile(start, end, "csv").content)
    }

    @Test
    fun `the name of a report file never has a folder`(): Unit = runBlocking {
        val names = mapOf(
            "attachment; filename=a.csv; size=3" to "a.csv",
            "attachment; filename=\"../../a.csv\"" to "a.csv",
            "attachment; filename=\"C:\\temp\\a.csv\"" to "a.csv",
            "attachment; filename=\"/b\\c/a.csv\"" to "a.csv",
            "attachment; filename=\"/b/c\\a.csv\"" to "a.csv",
            "attachment; filename=\"b/..\"" to "audd-airplay.csv",
            "attachment; filename=\" . \"" to "audd-airplay.csv",
            "attachment; filename=\"b/\"" to "audd-airplay.csv",
            "attachment; filename=\"\"" to "audd-airplay.csv",
            "attachment" to "audd-airplay.csv",
        )
        for ((disposition, name) in names) {
            assertEquals(name, FakeApi(csv(disposition)).streams.reportFile(start, end, "csv").filename, disposition)
        }
        val noName = answer(byteArrayOf(1), "application/octet-stream")
        assertEquals("audd-airplay.xlsx", FakeApi(noName).streams.reportFile(start, end, "xlsx").filename)
    }

    // ---- Errors ----

    @Test
    fun `an error of the API is the exception for its code`(): Unit = runBlocking {
        val tooLong = "Getting stream plays failed: from `from_time` to `to_time` can be at most 92 days."
        val error = apiError(612, tooLong)
        val api = FakeApi(error, error, error, error, apiError(613), apiError(904))
        val calls = listOf<suspend () -> Any>(
            { api.streams.plays().toList() },
            { api.streams.playsPage() },
            { api.streams.report(start, end) },
            { api.streams.reportFile(start, end, "csv") },
        )
        for (call in calls) {
            val thrown = assertThrows<AudDInvalidRequestException> { call() }
            assertEquals(612, thrown.errorCode)
            assertEquals(tooLong, thrown.serverMessage)
            assertEquals("req-1", thrown.requestId)
        }
        assertThrows<AudDRateLimitException> { api.streams.playsPage() }
        assertThrows<AudDSubscriptionException> { api.streams.playsPage() }
    }

    @Test
    fun `an answer that isn't a file is an error`(): Unit = runBlocking {
        suspend fun reportFile(answer: Answer) = FakeApi(answer).streams.reportFile(start, end, "csv")
        for ((answer, got) in listOf(
            success(ROWS) to "application/json",
            answer(HTML.toByteArray(), "Text/HTML; charset=utf-8") to "text/html",
            answer(CSV, type = null) to "no content type",
            answer(CSV, type = "") to "no content type",
        )) {
            val error = assertThrows<AudDSerializationException> { reportFile(answer) }
            assertEquals("Expected a csv file, got $got", error.message)
        }
        assertEquals(HTML, assertThrows<AudDSerializationException> { reportFile(answer(HTML.toByteArray(), "text/html")) }.rawText)

        // With an HTTP status from 400, it's the same as for every other call.
        assertThrows<AudDInvalidRequestException> { reportFile(apiError(906, status = HttpStatusCode.BadRequest)) }
        for (type in listOf("text/html", "text/csv", null)) {
            val error = assertThrows<AudDServerException> { reportFile(answer(CSV, type, status = HttpStatusCode.NotFound)) }
            assertEquals(404, error.httpStatus)
        }
    }

    @Test
    fun `requests are repeated like the ones of list`(): Unit = runBlocking {
        val lost: Answer = { throw IOException("connection reset") }
        for (failure in listOf(lost, json("{}", HttpStatusCode.InternalServerError), json("{}", HttpStatusCode.TooManyRequests))) {
            val api = FakeApi(failure, page(), failure, page(), failure, success(ROWS), failure, csv())
            callAll(api.streams)
            assertEquals(8, api.sent.size)
        }
        val api = FakeApi(lost, lost, lost)
        assertThrows<AudDConnectionException> { api.streams.reportFile(start, end, "csv") }
        assertEquals(3, api.sent.size)
    }

    @Test
    fun `the API gets 90 seconds for plays and 150 for a report, at each attempt`(): Unit = runBlocking {
        val failure = json("{}", HttpStatusCode.InternalServerError)
        val api = FakeApi(failure, page(), page(), failure, success(ROWS), failure, csv())
        callAll(api.streams)
        assertEquals(List(3) { 90_000L } + List(4) { 150_000L }, api.sent.map { it.limits.toSet().single() })
    }

    @Test
    fun `a client of your own can have a shorter limit, or none`(): Unit = runBlocking {
        fun slow(answer: Answer): Answer = {
            delay(100)
            answer()
        }
        val api = FakeApi(slow(page()), slow(page()), slow(success(ROWS)), slow(csv()))
        val impatient = HttpClient(api.engine) { install(HttpTimeout) { requestTimeoutMillis = 20 } }
        AudD(apiToken = "t", maxRetries = 1, httpClient = impatient).use { callAll(it.streams) }

        val simple = FakeApi(page(), page(), success(ROWS), csv())
        AudD(apiToken = "t", httpClient = HttpClient(simple.engine)).use { callAll(it.streams) }
        assertEquals(4, simple.sent.size)
    }

    @Test
    fun `there are no events, as for the other calls of streams`(): Unit = runBlocking {
        val events = mutableListOf<AudDEvent>()
        val api = FakeApi(success("[]"), page(), page(), success(ROWS), csv())
        AudD(apiToken = "t", engine = api.engine, onEvent = { events += it }).use {
            it.streams.list()
            callAll(it.streams)
        }
        assertEquals(emptyList<AudDEvent>(), events)
    }
}
