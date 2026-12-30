package io.audd

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

// The API can take a minute to answer. For an upload, the time also includes sending the file.
private const val CATALOG_TIMEOUT_MILLIS = 90_000L
private const val UPLOAD_TIMEOUT_MILLIS = 300_000L

/**
 * The custom-catalog endpoints manage the songs in your **private fingerprint
 * database**, so AudD's recognition can identify your own audio for your account
 * only.
 *
 * **This is NOT how you submit audio for music recognition.** For recognition,
 * call [AudD.recognize] (or [AudD.recognizeEnterprise] to scan beyond the first
 * 12 seconds of a file). A custom catalog requires special access — contact api@audd.io.
 * With this access, [AudD.recognize] searches your catalog instead of our music
 * database.
 */
public class CustomCatalog internal constructor(
    private val http: AudDHttp,
    private val criticalPolicy: RetryPolicy,
    private val readPolicy: RetryPolicy,
    private val mutatingPolicy: RetryPolicy,
) {
    private val apiBase = "https://api.audd.io"

    /**
     * Add (or replace) the song with this [audioId] in your private catalog.
     *
     * Track `audioId` ↔ song mappings on your side: [list] returns the IDs that
     * are in the catalog, and [delete] removes a song. The formats and the
     * limits: https://docs.audd.io/upload_audio_endpoint
     *
     * **NOT for music recognition.** See class docs.
     *
     * **Never retried automatically.** The upload is sent once: a failure (5xx,
     * connection error) surfaces as a clean exception, so check the error
     * before sending it again (an upload to an `audioId` that already holds a
     * song replaces it). This is independent of `AudD(maxRetries = ...)`.
     */
    public suspend fun add(audioId: Long, source: Source) {
        val reopen = prepareSource(source)
        post("upload", criticalPolicy, UPLOAD_TIMEOUT_MILLIS) {
            reopen().let { it.copy(data = it.data + ("audio_id" to audioId.toString())) }
        }
    }

    /**
     * All the songs in your catalog, sorted by their `audioId`. A song that's
     * still being added isn't in the list yet.
     */
    public suspend fun list(): List<CatalogSong> {
        val result = post("list", readPolicy, CATALOG_TIMEOUT_MILLIS) { RequestPart(emptyMap(), null) }
        return (result as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map { raw ->
            decodeObjectLeniently(CatalogSong.serializer(), raw).apply { extras = raw - CATALOG_SONG_KNOWN_KEYS }
        }
    }

    /**
     * Remove a song from your catalog. It isn't recognized anymore after that.
     * If there's no song with this [audioId], that isn't an error.
     */
    public suspend fun delete(audioId: Long) {
        val data = mapOf("audio_id" to audioId.toString())
        post("delete", mutatingPolicy, CATALOG_TIMEOUT_MILLIS) { RequestPart(data, null) }
    }

    /** Sends the form that [open] gives, for each attempt anew, and returns the `result`. */
    private suspend fun post(
        method: String,
        policy: RetryPolicy,
        timeoutMillis: Long,
        open: suspend () -> RequestPart,
    ): JsonElement? {
        val resp = retry(policy, shouldRetryByResponse = { shouldRetryResponse(it.httpStatus, policy.retryClass) }) {
            val form = open()
            transportAttempt(policy.retryClass) {
                http.postForm("$apiBase/$method/", form.data, form.file, minTimeoutMillis = timeoutMillis)
            }
        }
        return decodeSuccess(resp.httpStatus, resp.body, resp.requestId, customCatalogContext = true)
    }
}

private val CATALOG_SONG_KNOWN_KEYS: Set<String> = setOf("audio_id", "duration_ms")
