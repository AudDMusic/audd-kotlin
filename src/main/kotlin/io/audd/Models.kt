package io.audd

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI

/**
 * Project-wide JSON parser. Tolerates unknown server fields so the SDK
 * stays forward-compatible — the AudD API adds new metadata fields all the
 * time and we don't want a release to be required to keep parsing.
 */
internal val auddJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
    explicitNulls = false
}

/**
 * The streaming services that `streamingUrl` has links for.
 *
 * `wireName` is the service's name in the API, such as the key of its metadata
 * block.
 */
public enum class StreamingProvider(public val wireName: String) {
    SPOTIFY("spotify"),
    APPLE_MUSIC("apple_music"),
    DEEZER("deezer"),

    @Deprecated("Napster has shut down: there are no links to it.")
    NAPSTER("napster"),
    YOUTUBE("youtube"),
    ;

    /** What to add to a lis.tn link to be redirected to the service, or null if there is no redirect. */
    internal val lisTnKey: String?
        get() = when (this) {
            SPOTIFY -> "spotify"
            APPLE_MUSIC -> "apple"
            DEEZER -> "deezer"
            YOUTUBE -> "youtube"
            else -> null
        }
}

@Serializable
public data class MusicBrainzEntry(
    val id: String? = null,
    val title: String? = null,
    val length: Long? = null,
)

/**
 * A single recognition result.
 *
 * - When [audioId] is non-null this is a custom-catalog match (your own
 *   fingerprinted audio).
 * - When [audioId] is null and [artist] / [title] are present this is a
 *   public-catalog match.
 *
 * For exhaustive `when` pattern-matching, project to [RecognitionMatch].
 *
 * The metadata blocks ([appleMusic], [spotify], [deezer]) are exposed as
 * `Map<String, JsonElement>?` so the SDK stays forward-compatible with new
 * keys the AudD/provider APIs add. Use [streamingUrl] / [previewUrl] for the
 * common lookups, or read the keys directly via the maps.
 */
@Serializable
public data class RecognitionResult(
    val timecode: String? = null,
    @SerialName("audio_id") val audioId: Long? = null,
    val artist: String? = null,
    val title: String? = null,
    val album: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    val label: String? = null,
    @SerialName("song_link") val songLink: String? = null,
    val isrc: String? = null,
    val upc: String? = null,
    @SerialName("apple_music") val appleMusic: Map<String, JsonElement>? = null,
    val spotify: Map<String, JsonElement>? = null,
    val deezer: Map<String, JsonElement>? = null,
    @Deprecated("Napster has shut down, and the API no longer returns its data.")
    val napster: Map<String, JsonElement>? = null,
    val musicbrainz: List<MusicBrainzEntry>? = null,
) {
    /**
     * Server-side fields that aren't part of the typed surface, such as
     * per-account custom fields.
     *
     * Populated only when the result is parsed via the SDK's recognize path
     * (the [Json] decoder ignores unknown keys; the SDK's own decode step
     * captures them). Empty for results constructed manually or via direct
     * `Json.decodeFromJsonElement`.
     *
     * Keys are the server's wire names (snake_case). Values are raw
     * [JsonElement]s — call `.jsonPrimitive.contentOrNull` for a string,
     * `.jsonObject` / `.jsonArray` for nested structures.
     */
    public var extras: Map<String, JsonElement> = emptyMap()
        internal set

    public val isCustomMatch: Boolean get() = audioId != null
    public val isPublicMatch: Boolean get() = audioId == null && (artist != null || title != null)

    /**
     * Cover-art URL for `lis.tn`-hosted song_links, else `null`.
     *
     * The SDK appends `?thumb` (or `&thumb`) — only valid for hosts where
     * AudD's image endpoint exists. YouTube and other hosts return `null`.
     */
    public val thumbnailUrl: String?
        get() = lisTnUrl(songLink, "thumb")

    /**
     * Direct or redirect URL for a streaming provider, with smart fallback.
     *
     * Resolution order:
     * 1. **Direct URL from the metadata block** when the user requested that
     *    provider via `return=` (e.g. `apple_music["url"]`,
     *    `spotify["external_urls"]["spotify"]`, `deezer["link"]`). Direct = no
     *    redirect, faster for clients.
     * 2. **lis.tn redirect**, such as `"$songLink?spotify"`, when [songLink] is
     *    a lis.tn URL. Works regardless of whether `return=` was set.
     * 3. `null` when neither path resolves.
     *
     * `StreamingProvider.YOUTUBE` has only the lis.tn-redirect path.
     */
    public fun streamingUrl(provider: StreamingProvider): String? {
        val direct = directStreamingUrl(provider)
        if (direct != null) return direct
        return lisTnUrl(songLink, provider.lisTnKey)
    }

    private fun directStreamingUrl(provider: StreamingProvider): String? = when (provider) {
        StreamingProvider.APPLE_MUSIC -> appleMusic?.let { stringField(it, "url") }
        StreamingProvider.SPOTIFY -> spotify?.let { sp ->
            val ext = sp["external_urls"] as? JsonObject
            stringField(ext, "spotify") ?: stringField(sp, "uri")
        }
        StreamingProvider.DEEZER -> deezer?.let { stringField(it, "link") }
        // YouTube has no metadata block — only the lis.tn redirect path.
        else -> null
    }

    /**
     * All providers with a resolvable URL — direct or via lis.tn redirect.
     *
     * Empty when no metadata block carries a URL and [songLink] is not a
     * lis.tn URL.
     */
    public fun streamingUrls(): Map<StreamingProvider, String> {
        val out = LinkedHashMap<StreamingProvider, String>()
        for (p in StreamingProvider.values()) {
            val url = streamingUrl(p)
            if (url != null) out[p] = url
        }
        return out
    }

    /**
     * First available 30-second audio preview URL, in priority order:
     * `apple_music.previews[0].url` → `spotify.preview_url` → `deezer.preview`.
     *
     * **Note:** previews are governed by the respective providers' terms of
     * use (Apple Music, Spotify, Deezer). The SDK consumer is responsible for
     * honoring those terms — including caching restrictions, attribution
     * requirements, and any redistribution constraints.
     */
    public fun previewUrl(): String? {
        val applePreviews = (appleMusic?.get("previews") as? JsonArray)
        if (applePreviews != null && applePreviews.isNotEmpty()) {
            val first = applePreviews[0] as? JsonObject
            val url = stringField(first, "url")
            if (!url.isNullOrEmpty()) return url
        }
        val spurl = stringField(spotify, "preview_url")
        if (!spurl.isNullOrEmpty()) return spurl
        val dz = stringField(deezer, "preview")
        if (!dz.isNullOrEmpty()) return dz
        return null
    }

    /** Project this result onto the sealed [RecognitionMatch] sum type. */
    public fun toMatch(): RecognitionMatch = if (audioId != null) {
        RecognitionMatch.Custom(this)
    } else {
        RecognitionMatch.Public(this)
    }
}

/**
 * Sealed projection over [RecognitionResult] for exhaustive `when` branches.
 *
 * Use:
 * ```kotlin
 * when (val match = result.toMatch()) {
 *   is RecognitionMatch.Public -> ... match.value.artist ...
 *   is RecognitionMatch.Custom -> ... match.value.audioId ...
 * }
 * ```
 */
public sealed interface RecognitionMatch {
    public val value: RecognitionResult

    public data class Public(override val value: RecognitionResult) : RecognitionMatch
    public data class Custom(override val value: RecognitionResult) : RecognitionMatch
}

/**
 * A single match from the enterprise endpoint.
 *
 * - When [audioId] is non-null this is a custom-catalog match (your own
 *   fingerprinted audio).
 * - When [audioId] is null and [artist] / [title] are present this is a
 *   public-catalog match.
 */
@Serializable
public data class EnterpriseMatch(
    val score: Int? = null,
    val timecode: String? = null,
    @SerialName("audio_id") val audioId: Long? = null,
    val artist: String? = null,
    val title: String? = null,
    val album: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    val label: String? = null,
    val isrc: String? = null,
    val upc: String? = null,
    @SerialName("song_link") val songLink: String? = null,
    @SerialName("start_offset") val startOffset: Double? = null,
    @SerialName("end_offset") val endOffset: Double? = null,
    /**
     * Where this song plays in the uploaded file, in seconds: the chunk's
     * file-relative offset plus [startOffset] / [endOffset]. Computed by the
     * SDK from the enterprise chunk anchor — not a wire field. `null` when the
     * chunk carried no parseable offset; [endSeconds] also when there is no
     * [endOffset].
     */
    @Transient val startSeconds: Double? = null,
    @Transient val endSeconds: Double? = null,
) {
    /**
     * Server-side fields outside the typed surface. See [RecognitionResult.extras].
     */
    public var extras: Map<String, JsonElement> = emptyMap()
        internal set

    public val isCustomMatch: Boolean get() = audioId != null
    public val isPublicMatch: Boolean get() = audioId == null && (artist != null || title != null)

    /** Cover-art URL for `lis.tn`-hosted song_links, else `null`. */
    public val thumbnailUrl: String?
        get() = lisTnUrl(songLink, "thumb")

    /**
     * lis.tn redirect URL for the given streaming provider.
     *
     * Enterprise responses carry no metadata blocks, so the only path is the
     * lis.tn redirect. Returns `null` when [songLink] is missing or off-host.
     */
    public fun streamingUrl(provider: StreamingProvider): String? =
        lisTnUrl(songLink, provider.lisTnKey)

    /** All providers' lis.tn redirect URLs. Empty when [songLink] is non-lis.tn. */
    public fun streamingUrls(): Map<StreamingProvider, String> {
        val out = LinkedHashMap<StreamingProvider, String>()
        for (p in StreamingProvider.values()) {
            val url = streamingUrl(p)
            if (url != null) out[p] = url
        }
        return out
    }
}

@Serializable
internal data class EnterpriseChunkResult(
    val songs: List<EnterpriseMatch> = emptyList(),
    val offset: String? = null,
)

@Serializable
public data class Stream(
    @SerialName("radio_id") val radioId: Long? = null,
    val url: String? = null,
    @SerialName("stream_running") val streamRunning: Boolean? = null,
    @SerialName("longpoll_category") val longpollCategory: String? = null,
)

/**
 * One candidate song in a stream-callback recognition match.
 *
 * Almost every match has exactly one song; rare extras live on
 * [StreamCallbackMatch.alternatives].
 *
 * [audioId] is set only on a song from your custom catalog: the `audio_id` you
 * added it with.
 */
@Serializable
public data class StreamCallbackSong(
    val artist: String? = null,
    val title: String? = null,
    val score: Int? = null,
    val album: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    val label: String? = null,
    @SerialName("song_link") val songLink: String? = null,
    val isrc: String? = null,
    val upc: String? = null,
    @SerialName("apple_music") val appleMusic: Map<String, JsonElement>? = null,
    val spotify: Map<String, JsonElement>? = null,
    val deezer: Map<String, JsonElement>? = null,
    @Deprecated("Napster has shut down, and the API no longer returns its data.")
    val napster: Map<String, JsonElement>? = null,
    val musicbrainz: List<MusicBrainzEntry>? = null,
    @SerialName("audio_id") val audioId: Long? = null,
) {
    /**
     * Server-side fields outside the typed surface. See [RecognitionResult.extras]
     * for the full convention.
     */
    public var extras: Map<String, JsonElement> = emptyMap()
        internal set
}

/**
 * One recognition event from a stream callback or longpoll: one play of a song.
 *
 * Carries the top match in [song]; [alternatives] holds other candidates for
 * the same play. They may have a different [StreamCallbackSong.artist] /
 * [StreamCallbackSong.title] from the top song, so don't assume entries are
 * equivalent.
 */
public data class StreamCallbackMatch internal constructor(
    val radioId: Long? = null,
    val timestamp: String? = null,
    val playLength: Int? = null,
    val song: StreamCallbackSong? = null,
    val alternatives: List<StreamCallbackSong> = emptyList(),
) {
    /**
     * Server-side fields outside the typed surface. See [RecognitionResult.extras].
     */
    public var extras: Map<String, JsonElement> = emptyMap()
        internal set

    /**
     * The full server-sent JSON object for this callback (including the outer
     * `status` / `time` envelope). Empty when constructed in code rather than
     * parsed off the wire.
     */
    public var rawResponse: JsonObject = JsonObject(emptyMap())
        internal set
}

/**
 * One stored play of a song on a stream: what the callback for it had, plus
 * [playId] and [startTime]. Code for a callback's match also works with a
 * play: pass it [match].
 */
public data class StreamPlay internal constructor(
    /** The ID of the play. It's the same in every request, so you can use it as a key. */
    val playId: String?,
    /** When the play started, in seconds since 1970. [timestamp] has the same time as text, in UTC. */
    val startTime: Long?,
    val match: StreamCallbackMatch,
) {
    public val radioId: Long? get() = match.radioId
    public val timestamp: String? get() = match.timestamp

    /** In seconds. `null` for streams that you added with `callbacks = "before"`. */
    public val playLength: Int? get() = match.playLength

    /** The top match. A play without a song has one without any values here. */
    public val song: StreamCallbackSong get() = match.song ?: StreamCallbackSong()

    /** Other candidates for the same play. See [StreamCallbackMatch]. */
    public val alternatives: List<StreamCallbackSong> get() = match.alternatives

    /**
     * Server-side fields outside the typed surface. See [RecognitionResult.extras].
     */
    public val extras: Map<String, JsonElement> get() = match.extras

    /** The play as the API returned it. */
    public val rawResponse: JsonObject get() = match.rawResponse
}

/** One page of stored plays. */
public data class StreamPlaysPage internal constructor(
    val plays: List<StreamPlay>,
    /** Pass it as `cursor` to get the next page. `null` on the last page. */
    val nextCursor: String?,
) {
    /**
     * Server-side fields outside the typed surface. See [RecognitionResult.extras].
     */
    public var extras: Map<String, JsonElement> = emptyMap()
        internal set
}

/**
 * One row of an airplay report: how often a song was played.
 *
 * [radioId] is set if the report is grouped by stream, and [date]
 * (`YYYY-MM-DD`, in the time zone of the report) if it's grouped by day.
 * [audioId] is set only for a song from your custom catalog.
 */
@Serializable
public data class StreamReportRow(
    @SerialName("radio_id") val radioId: Long? = null,
    val date: String? = null,
    val artist: String = "",
    val title: String = "",
    val album: String = "",
    val label: String = "",
    val isrc: String = "",
    val upc: String = "",
    @SerialName("audio_id") val audioId: Long? = null,
    val plays: Int = 0,
    /**
     * The length of all these plays together, in seconds. A play without a
     * length adds nothing, for example each play of a stream that you added
     * with `callbacks = "before"`.
     */
    @SerialName("play_length") val playLength: Long = 0,
) {
    /**
     * Server-side fields outside the typed surface. See [RecognitionResult.extras].
     */
    public var extras: Map<String, JsonElement> = emptyMap()
        internal set
}

/** A song in your custom catalog: the `audio_id` that you added it with, and its length in milliseconds. */
@Serializable
public data class CatalogSong(
    @SerialName("audio_id") val audioId: Long? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
) {
    /**
     * Server-side fields outside the typed surface. See [RecognitionResult.extras].
     */
    public var extras: Map<String, JsonElement> = emptyMap()
        internal set
}

/** An airplay report as a CSV or Excel file. */
public class StreamReportFile internal constructor(
    /** A name for the file, for example `audd-airplay-20261201-20261231.csv`. It never has a folder. */
    public val filename: String,
    public val content: ByteArray,
) {
    override fun toString(): String = "StreamReportFile(filename=$filename, ${content.size} bytes)"
}

/**
 * Lifecycle-event variant of a stream callback (e.g. "stream stopped",
 * "can't connect to the audiostream").
 */
@Serializable
public data class StreamCallbackNotification(
    @SerialName("radio_id") val radioId: Long? = null,
    @SerialName("stream_running") val streamRunning: Boolean? = null,
    @SerialName("notification_code") val notificationCode: Int? = null,
    @SerialName("notification_message") val notificationMessage: String? = null,
    /** Outer `time` field carried alongside the notification block. */
    val time: Int? = null,
) {
    /**
     * Server-side fields outside the typed surface. See [RecognitionResult.extras].
     */
    public var extras: Map<String, JsonElement> = emptyMap()
        internal set

    /** The full server-sent JSON object. Empty when constructed in code. */
    public var rawResponse: JsonObject = JsonObject(emptyMap())
        internal set
}

/**
 * Sealed sum type returned by [parseCallback] / [Streams.parseCallback]. Use
 * exhaustive `when` to discriminate:
 *
 * ```kotlin
 * when (val parsed = parseCallback(bytes)) {
 *     is CallbackEvent.Match        -> println(parsed.match.song?.artist)
 *     is CallbackEvent.Notification -> println(parsed.notification.notificationMessage)
 * }
 * ```
 */
public sealed interface CallbackEvent {
    public data class Match(val match: StreamCallbackMatch) : CallbackEvent
    public data class Notification(val notification: StreamCallbackNotification) : CallbackEvent
}

@Serializable
public data class LyricsResult(
    val artist: String? = null,
    val title: String? = null,
    val lyrics: String? = null,
    @SerialName("song_id") val songId: Long? = null,
    val media: String? = null,
    @SerialName("full_title") val fullTitle: String? = null,
    @SerialName("artist_id") val artistId: Long? = null,
    @SerialName("song_link") val songLink: String? = null,
)

// ---- internal helpers shared by streaming-URL helpers ----

/** Append `?<key>` (or `&<key>`) to [songLink] if it's a lis.tn URL. Null for any other link, and without a key. */
internal fun lisTnUrl(songLink: String?, key: String?): String? {
    if (songLink.isNullOrEmpty() || key == null) return null
    val parsed = runCatching { URI(songLink) }.getOrNull() ?: return null
    if (parsed.host != "lis.tn") return null
    val sep = if (parsed.query.isNullOrEmpty()) "?" else "&"
    return "$songLink${sep}$key"
}

/** Read a string field from a metadata-block map, returning null on missing or non-string. */
internal fun stringField(map: Map<String, JsonElement>?, key: String): String? {
    if (map == null) return null
    val el = map[key] ?: return null
    if (el is JsonNull) return null
    val prim = el as? JsonPrimitive ?: return null
    if (!prim.isString) return null
    return prim.contentOrNull
}
