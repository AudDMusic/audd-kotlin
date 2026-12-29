package io.audd

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull

// Stored plays and airplay reports: the form fields of a request, and what the answers mean. No HTTP.

// The API gives up after 1 minute for plays and after 2 minutes for a report.
internal const val PLAYS_TIMEOUT_MILLIS = 90_000L
internal const val REPORT_TIMEOUT_MILLIS = 150_000L

private const val DAY_SECONDS = 86_400L

/** One request can ask for at most 92 days. */
private const val PART_SECONDS = 90 * DAY_SECONDS
private const val HUNDRED_YEARS_SECONDS = 36_525 * DAY_SECONDS

/** The form fields of a request: the [typed] ones that have a value, and the [extra] ones with other names. */
internal fun requestFields(extra: Map<String, String>?, vararg typed: Pair<String, Any?>): Map<String, String> = buildMap {
    if (extra != null) putAll(extra)
    for ((name, value) in typed) if (value != null) put(name, value.toString())
}

/** The fields for the next page. Its [cursor] stands for the streams, the times and the order, so these are left out. */
internal fun nextPageFields(fields: Map<String, String>, cursor: String): Map<String, String> =
    fields - setOf("radio_id", "from_time", "to_time", "order") + ("cursor" to cursor)

/** The `radio_id` field: one ID, or several separated by commas. */
internal fun radioIdField(radioIds: Iterable<Long>?): String? {
    val joined = radioIds?.joinToString(",")
    require(joined != "") { "radioIds is empty. Leave it out to ask for all of your streams" }
    return joined
}

/** A longer range is a mistake, and it would be split into thousands of requests. */
internal fun requirePossibleRange(from: Long?, end: Long) {
    require(from == null || end - from <= HUNDRED_YEARS_SECONDS) {
        "The time range is more than 100 years long. For all plays until now, leave out toTime. " +
            "For a time in milliseconds, use Instant.ofEpochMilli"
    }
}

/** The ranges to ask for one after another, in the order of the plays. Without a [to], the range ends [now]. */
internal fun partsOf(from: Long?, to: Long?, now: Long, order: String): List<Pair<Long?, Long?>> {
    if (from == null) return listOf(null to to)
    val parts = mutableListOf<Pair<Long?, Long?>>()
    var start: Long = from
    // A rest of up to a day goes into the last part. "The last 5 seconds" would fail as a request
    // of its own if the clock here is a bit fast: it would begin in the server's future.
    while ((to ?: now) - start > PART_SECONDS + DAY_SECONDS) {
        parts += start to start + PART_SECONDS
        start += PART_SECONDS
    }
    parts += start to to
    return if (order == "desc") parts.reversed() else parts
}

/** The fields that a play has and a callback doesn't. */
@Serializable
private class PlayFields(
    @SerialName("play_id") val playId: String? = null,
    @SerialName("start_time") val startTime: Long? = null,
)

private fun parsePlay(raw: JsonObject): StreamPlay {
    val fields = decodeObjectLeniently(PlayFields.serializer(), raw)
    return StreamPlay(fields.playId, fields.startTime, parseMatch(JsonObject(raw - setOf("play_id", "start_time")), raw))
}

internal fun parsePlaysPage(result: JsonElement?): StreamPlaysPage {
    val fields = result as? JsonObject ?: JsonObject(emptyMap())
    val page = StreamPlaysPage(
        plays = objects(fields["plays"]).map(::parsePlay),
        nextCursor = fields.primitive("next_cursor")?.contentOrNull?.ifEmpty { null },
    )
    page.extras = fields - setOf("plays", "next_cursor")
    return page
}

internal fun parseReport(result: JsonElement?): List<StreamReportRow> =
    objects((result as? JsonObject)?.get("rows")).map { raw ->
        val row = decodeObjectLeniently(StreamReportRow.serializer(), raw)
        row.extras = raw - REPORT_ROW_KNOWN_KEYS
        row
    }

private val REPORT_ROW_KNOWN_KEYS: Set<String> = setOf(
    "radio_id", "date", "artist", "title", "album", "label", "isrc", "upc", "audio_id", "plays", "play_length",
)

/** The objects in [list]. Anything else in it is skipped, and without a list, there are none. */
private fun objects(list: JsonElement?): List<JsonObject> =
    (list as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

private val FILENAME = Regex("filename=\"?([^\";]+)")

internal fun parseReportFile(resp: FileResult, format: String): StreamReportFile {
    val type = resp.contentType.orEmpty().substringBefore(';').trim().lowercase()
    val failed = resp.httpStatus >= HTTP_CLIENT_ERROR_FLOOR
    if (failed || type in setOf("", "application/json", "text/html")) {
        val text = resp.content.decodeToString()
        if (failed || type == "application/json") decodeSuccess(resp.httpStatus, text, resp.requestId) // throws if it's an error
        throw AudDSerializationException("Expected a $format file, got ${type.ifEmpty { "no content type" }}", rawText = text)
    }
    // Only the name: a folder in it would be a surprise for somebody who saves the file.
    val name = FILENAME.find(resp.contentDisposition.orEmpty())?.groupValues?.get(1).orEmpty()
        .substringAfterLast('/').substringAfterLast('\\').trim('.', ' ')
    return StreamReportFile(name.ifEmpty { "audd-airplay.$format" }, resp.content)
}
