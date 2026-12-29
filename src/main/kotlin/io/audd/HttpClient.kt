package io.audd

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.InputProvider
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.streams.asInput
import java.util.concurrent.atomic.AtomicReference

/** A single HTTP exchange wrapped for the SDK's response-decoder. */
internal data class HttpResult(
    val httpStatus: Int,
    val body: String,
    val requestId: String?,
)

/** Like [HttpResult], for an answer that can be a file: its bytes as they came. */
internal class FileResult(
    val httpStatus: Int,
    val content: ByteArray,
    val contentType: String?,
    val contentDisposition: String?,
    val requestId: String?,
)

internal data class Timeouts(
    val connectMillis: Long = 30_000L,
    val readMillis: Long = 60_000L,
    val writeMillis: Long = 60_000L,
)

internal val ENTERPRISE_TIMEOUTS = Timeouts(connectMillis = 30_000L, readMillis = 3_600_000L, writeMillis = 3_600_000L)

internal class AudDHttp(
    apiToken: String,
    private val timeouts: Timeouts = Timeouts(),
    engine: HttpClientEngine? = null,
    httpClient: HttpClient? = null,
) : AutoCloseable {

    /**
     * Token cell — `AtomicReference` so [setApiToken] is safe to call from any
     * thread concurrently with in-flight requests. In-flight requests carry
     * the token they read at request-build time; new requests pick up the
     * rotated value.
     */
    private val tokenRef: AtomicReference<String> = AtomicReference(apiToken)

    private val ownsClient: Boolean
    private val client: HttpClient

    init {
        when {
            httpClient != null -> {
                client = httpClient
                ownsClient = false
            }
            engine != null -> {
                client = HttpClient(engine) { configure() }
                ownsClient = true
            }
            else -> {
                client = HttpClient(CIO) { configure() }
                ownsClient = true
            }
        }
    }

    private fun io.ktor.client.HttpClientConfig<*>.configure() {
        install(HttpTimeout) {
            connectTimeoutMillis = timeouts.connectMillis
            requestTimeoutMillis = timeouts.readMillis
            socketTimeoutMillis = timeouts.readMillis
        }
        expectSuccess = false
    }

    /** Replace the api_token used for subsequent requests. Empty values rejected. */
    fun setApiToken(newToken: String) {
        require(newToken.isNotBlank()) { "newToken must be non-empty" }
        tokenRef.set(newToken)
    }

    /**
     * POST a multipart form. The api_token travels in the form body, never in the URL.
     *
     * @param minTimeoutMillis see [raiseTimeouts].
     */
    suspend fun postForm(
        url: String,
        data: Map<String, String>,
        file: FilePart? = null,
        minTimeoutMillis: Long? = null,
    ): HttpResult = wrap(post(url, data, file, minTimeoutMillis))

    /** [postForm] for an answer that can be a file. */
    suspend fun postFormForFile(url: String, data: Map<String, String>, minTimeoutMillis: Long): FileResult {
        val response = post(url, data, null, minTimeoutMillis)
        return FileResult(
            httpStatus = response.status.value,
            content = response.bodyAsBytes(),
            contentType = response.headers[HttpHeaders.ContentType],
            contentDisposition = response.headers[HttpHeaders.ContentDisposition],
            requestId = requestId(response.headers),
        )
    }

    private suspend fun post(url: String, data: Map<String, String>, file: FilePart?, minTimeoutMillis: Long?): HttpResponse {
        val full = data.toMutableMap()
        full["api_token"] = tokenRef.get()
        return client.post(url) {
            headers { append(HttpHeaders.UserAgent, userAgent()) }
            raiseTimeouts(minTimeoutMillis)
            setBody(
                MultiPartFormDataContent(
                    formData {
                        full.forEach { (k, v) -> append(k, v) }
                        if (file != null) {
                            append(
                                key = "file",
                                value = InputProvider(file.size) { file.open().asInput() },
                                headers = io.ktor.http.Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"${headerFileName(file.filename)}\"")
                                    append(HttpHeaders.ContentType, file.contentType)
                                },
                            )
                        }
                    },
                ),
            )
        }
    }

    /**
     * GET without the api_token. The one GET endpoint, longpoll, is
     * authorized by its category, so the token never goes into a URL (where
     * proxies, access logs and exception messages would see it).
     *
     * @param minTimeoutMillis see [raiseTimeouts].
     */
    suspend fun get(url: String, params: Map<String, String>, minTimeoutMillis: Long? = null): HttpResult {
        val response = client.get(url) {
            headers { append(HttpHeaders.UserAgent, userAgent()) }
            params.forEach { (k, v) -> if (k != "api_token") parameter(k, v) }
            raiseTimeouts(minTimeoutMillis)
        }
        return wrap(response)
    }

    /**
     * Raises the request and socket timeouts of this call to at least
     * [minMillis], if it's set: for a longpoll that holds the connection open
     * while it waits for events, and for answers that take the server longer.
     */
    private fun HttpRequestBuilder.raiseTimeouts(minMillis: Long?) {
        if (minMillis == null || client.pluginOrNull(HttpTimeout) == null) return
        val millis = maxOf(minMillis, timeouts.readMillis)
        timeout {
            requestTimeoutMillis = millis
            socketTimeoutMillis = millis
        }
    }

    private suspend fun wrap(response: HttpResponse): HttpResult = HttpResult(
        httpStatus = response.status.value,
        body = response.bodyAsText(),
        requestId = requestId(response.headers),
    )

    override fun close() {
        if (ownsClient) client.close()
    }
}

internal fun requestId(headers: Headers): String? =
    headers["x-request-id"] ?: headers["X-Request-ID"]

/**
 * [name] as it stands between the quotation marks of a multipart header. A
 * quotation mark or a control character in it is percent-encoded: written as it
 * is, it would end the file name, or Ktor would refuse the header.
 */
private fun headerFileName(name: String): String = buildString {
    for (ch in name) if (ch == '"' || ch < ' ') append("%%%02X".format(ch.code)) else append(ch)
}
