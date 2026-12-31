# audd-kotlin

[![Powered by AudD](https://img.shields.io/badge/Music_Recognition-AudD_API-2a4eef)](https://audd.io)
[![CI](https://github.com/AudDMusic/audd-kotlin/actions/workflows/ci.yml/badge.svg)](https://github.com/AudDMusic/audd-kotlin/actions/workflows/ci.yml)
[![Contract](https://github.com/AudDMusic/audd-kotlin/actions/workflows/contract.yml/badge.svg)](https://github.com/AudDMusic/audd-kotlin/actions/workflows/contract.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.audd/audd-kotlin.svg)](https://central.sonatype.com/artifact/io.audd/audd-kotlin)

Official Kotlin SDK for [music recognition API](https://audd.io): identify music from a short audio clip, a long audio file, or a live stream.

The API itself is so simple that it can easily be used even without an SDK: [docs.audd.io](https://docs.audd.io).

## Quickstart

```kotlin
implementation("io.audd:audd-kotlin:1.7.0")
```

Get your API token at [dashboard.audd.io](https://dashboard.audd.io). The first 300 requests are free.

Recognize from a URL:

```kotlin
import io.audd.AudD
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    AudD("your-api-token").use { audd ->
        val result = audd.recognize("https://audd.tech/example.mp3")
        if (result != null) println("${result.artist} — ${result.title}")
    }
}
```

Recognize from a local file:

```kotlin
import io.audd.AudD
import io.audd.Source
import java.io.File
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    AudD("your-api-token").use { audd ->
        val result = audd.recognize(Source.FilePath(File("/path/to/clip.mp3")))
        if (result != null) println("${result.artist} — ${result.title}")
    }
}
```

`recognize` accepts a URL string directly, or a `Source` — `Source.Url`, `Source.FilePath`, `Source.Bytes`, or `Source.Stream`. It returns a `RecognitionResult` on a match, or `null` when the clip isn't recognized.

For longer audio files (full-length songs, short-form videos, podcasts, broadcasts, DJ sets), use `recognizeEnterprise(source, limit = ...)` — it returns a `List<EnterpriseMatch>`, one per song detected across the file.

## Authentication

Pass the token positionally:

```kotlin
val audd = AudD("your-token")
```

Or omit it and set `AUDD_API_TOKEN` in the environment — the SDK reads it on construction. `AudD.fromEnvironment()` is the discoverable factory for the same fallback:

```kotlin
val audd = AudD.fromEnvironment()
```

For long-running services that rotate tokens (e.g. from a secret manager), call `audd.setApiToken(newToken)`. In-flight requests finish on the previous token; subsequent requests use the new one. Safe to call from any thread.

## What you get back

By default `recognize` returns the core tags plus AudD's universal song link — no metadata-block opt-in needed:

```kotlin
import io.audd.AudD
import io.audd.StreamingProvider
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    AudD.fromEnvironment().use { audd ->
        val result = audd.recognize("https://audd.tech/example.mp3") ?: error("no match")

        // Core tags
        println("${result.artist} — ${result.title}")
        println("${result.album} ${result.releaseDate} ${result.label}")

        // AudD's universal song page — links into every provider
        println(result.songLink)

        // Helpers — driven off songLink, work without any returnMetadata opt-in
        println(result.thumbnailUrl)                              // cover-art URL, or null
        println(result.streamingUrl(StreamingProvider.SPOTIFY))   // direct or lis.tn redirect, or null
        println(result.streamingUrls())                           // Map<StreamingProvider, String>
    }
}
```

If you need provider-specific metadata blocks, opt in per call. Request only what you need — each provider you ask for adds latency:

```kotlin
val result = audd.recognize(
    "https://audd.tech/example.mp3",
    returnMetadata = listOf("apple_music", "spotify"),
)
println(result?.appleMusic?.get("url"))    // direct Apple Music link
println(result?.spotify?.get("uri"))       // spotify:track:...
println(result?.previewUrl())              // first preview across requested providers, or null
```

Valid `returnMetadata` values: `apple_music`, `spotify`, `deezer`, `musicbrainz`. The corresponding properties (`appleMusic`, `spotify`, `deezer`, `musicbrainz`) are `null` when not requested.

`EnterpriseMatch` (returned by `recognizeEnterprise`) carries the same core tags plus `score`, `isrc`, `upc`. Custom-catalog matches carry `audioId` instead of the public-catalog tags, with the same `isCustomMatch` / `isPublicMatch` helpers as `RecognitionResult`. Access to `isrc`, `upc`, and `score` requires a Startup plan or higher — [contact us](mailto:api@audd.io) for enterprise features.

`startSeconds` and `endSeconds` give where the song plays in the uploaded file, in seconds, measured from the start of the file. They are precise because `recognizeEnterprise` requests accurate offsets by default (pass `accurateOffsets = false` to opt out). If the response doesn't say where the song ends, `endSeconds` is `null`. Behind them, `startOffset` and `endOffset` are the raw fragment-relative offsets in milliseconds; `startSeconds` / `endSeconds` add the matching fragment's position in the file, so they are the values to read.

For exhaustive `when` on the two match flavours (public-catalog vs. your custom catalog), project to the sealed `RecognitionMatch`:

```kotlin
when (val match = result.toMatch()) {
    is RecognitionMatch.Public -> println("public: ${match.value.artist}")
    is RecognitionMatch.Custom -> println("custom audio_id=${match.value.audioId}")
}
```

## Reading additional metadata

The typed models cover what AudD documents. To read additional fields the server returns, go through `extras`:

```kotlin
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Top-level extras outside the typed surface
val genre = result.extras["genre"]?.jsonPrimitive?.contentOrNull

// Nested extras inside a typed metadata block (the block itself is already
// a Map<String, JsonElement>, so unknown fields are first-class)
val artwork = result.appleMusic?.get("artwork")
```

This is the supported API for fields outside the typed surface, such as per-account custom fields.

For sending arbitrary form fields the typed parameters don't cover, pass an `extraParameters` map:

```kotlin
val result = audd.recognize(
    Source.FilePath("/tmp/snippet.wav"),
    returnMetadata = listOf("apple_music"),
    extraParameters = mapOf("my_custom_flag" to "1"),
)
```

Typed parameters win on collision.

## Errors

Every server-side error becomes a typed exception. The hierarchy lets you handle whole families with one `catch` and gives `when` exhaustiveness on `AudDApiException` subtypes:

```
AudDException
├── AudDConnectionException         # network / TLS / timeout
├── AudDSerializationException      # malformed JSON
└── AudDApiException                # status=error from server
    ├── AudDAuthenticationException     # 900 / 901 / 903
    ├── AudDQuotaException              # 902
    ├── AudDSubscriptionException       # 904 / 905
    │   └── AudDCustomCatalogAccessException  # 904 / 905 from customCatalog
    ├── AudDInvalidRequestException     # 50 / 51 / 600 / 601 / 602 / 612 / 700–702 / 906
    ├── AudDInvalidAudioException       # 300 / 400 / 500
    ├── AudDStreamLimitException        # 610
    ├── AudDRateLimitException          # 611 / 613 / 614
    ├── AudDNotReleasedException        # 907
    ├── AudDBlockedException            # 19 / 31337
    ├── AudDNeedsUpdateException        # 20
    └── AudDServerException             # 100 / 1000 / unknown
```

Idiomatic catch via `when`:

```kotlin
import io.audd.*

try {
    val result = audd.recognize("https://audd.tech/example.mp3")
} catch (e: AudDException) {
    when (e) {
        is AudDAuthenticationException -> error("check your token: [#${e.errorCode}] ${e.serverMessage}")
        is AudDInvalidAudioException   -> println("audio rejected: ${e.serverMessage}")
        is AudDApiException            -> println("AudD #${e.errorCode}: ${e.serverMessage} (request_id=${e.requestId})")
        is AudDConnectionException     -> println("connection: ${e.message}")
        is AudDSerializationException  -> println("bad payload: ${e.message}")
    }
}
```

Every `AudDApiException` carries `errorCode`, `serverMessage`, `httpStatus`, `requestId`, `requestedParams`, `requestMethod`, `brandedMessage`, and `rawResponse` — enough to log a full incident or open a support ticket.

A network failure that outlasts the retries arrives as `AudDConnectionException`, with the underlying exception in `original`. Coroutine cancellation, `withTimeout` included, is not an `AudDException`: it cancels the request in flight and propagates unchanged.

## Configuration

```kotlin
import io.audd.AudD
import io.audd.AudDEvent

val audd = AudD(
    apiToken = "your-token",
    maxRetries = 3,                 // attempts per call, the first one included
    backoffFactor = 0.5,            // initial backoff seconds (jittered)
    onEvent = { e: AudDEvent -> println(e) },
)
```

**Timeouts.** One attempt may take up to 60 seconds (90 for [past plays](#past-plays-and-airplay-reports) and the [custom catalog](#custom-catalog-advanced), 150 for airplay reports, 5 minutes for an upload to the custom catalog), or up to 1 hour for the enterprise endpoint, with up to 30 seconds of it to connect. A longpoll request gets its `timeoutSeconds` plus 15 seconds when that is longer. Inject your own `HttpClient` or `HttpClientEngine` to override.

**Retries.** Calls are classified by cost and retried accordingly:

| Class         | Endpoints                                                 | Retried                                       |
|---------------|-----------------------------------------------------------|-----------------------------------------------|
| `RECOGNITION` | `recognize`, `recognizeEnterprise`, `advanced.*`          | when no connection could be made, after a 5xx |
| `READ`        | `streams.list`, `streams.getCallbackUrl`, past plays, airplay reports, `customCatalog.list`, longpoll | after any network error and a 5xx             |
| `MUTATING`    | `streams.setCallbackUrl`, `streams.add`, `streams.delete`, `customCatalog.delete` | when no connection could be made              |
| `CRITICAL`    | `customCatalog.add`                                       | never — exactly one attempt                   |

A 5xx arrives after the upload, so each retry of a recognition sends the audio again: with `maxRetries = 1`, every call is sent once. After a timeout, or when the connection breaks after the upload, a recognition isn't sent again, because the server may already have the audio. `customCatalog.add` uses the `CRITICAL` class: it is never retried automatically, so check the error before sending it again (an upload to an `audioId` that already holds a song replaces it).

`maxRetries` counts attempts, the first one included: `maxRetries = 1` (or `0`) sends each call once.

**Custom HTTP client.** The SDK is built on Ktor 3. Pass `engine = ` (`HttpClientEngine`) or `httpClient = ` (a fully-configured `HttpClient`) to plug in proxies, mTLS, custom transports, or shared connection pools.

**Inspection.** Pass `onEvent = ` to receive an immutable `AudDEvent` for every request / response / exception — useful for metrics, tracing, or dropping a `requestId` into your logs. Events never carry the api_token or request bytes; exceptions raised from the hook are swallowed so observability can't break the request path.

**Deprecated parameters.** A request that uses one is answered as before, and the SDK logs the API's message about it as a warning (SLF4J). Pass `onDeprecation = ` to receive the message instead.

A single `AudD` instance is safe to share across coroutines — construct it once at startup and reuse it. Always `close()` (or use `use { }`) to release the underlying HTTP transports.

## Streams

Real-time recognition off radio streams, broadcast feeds, and any other long-running URL. Configure once, then receive callbacks on your server, longpoll for events, or [read the plays later](#past-plays-and-airplay-reports).

```kotlin
audd.streams.setCallbackUrl("https://your.server/audd-callback")
audd.streams.add("https://your.stream.url/listen.m3u8", radioId = 42L)

for (stream in audd.streams.list()) {
    println("${stream.radioId} ${stream.url} running=${stream.streamRunning}")
}
```

In your callback receiver, parse the body of each POST:

```kotlin
import io.audd.AudDSerializationException
import io.audd.CallbackEvent
import io.audd.parseCallback

fun onCallback(body: ByteArray) {
    try {
        when (val event = parseCallback(body)) {
            is CallbackEvent.Match -> println("${event.match.song?.artist} — ${event.match.song?.title}")
            is CallbackEvent.Notification -> println("notification: ${event.notification.notificationMessage}")
        }
    } catch (e: AudDSerializationException) {
        println("not a callback: ${e.message}")
    }
}
```

Answer `200 OK` to every POST on the callback path, and log a body you can't read: a callback that gets another status is [put in a queue and sent again](https://docs.audd.io/streams#using-callbacks).

A match is one play of a song. `match.song` is the top match; `match.alternatives` can have other candidates for the same play, sometimes with a different artist or title.

`parseCallback` accepts `ByteArray`, `String`, or an already-parsed `JsonObject` — pick whichever your framework hands you.

#### Per-framework wiring

**Ktor**:

```kotlin
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing

fun Application.auddRoutes() {
    routing {
        post("/audd-callback") {
            onCallback(call.receive<ByteArray>())
            call.respond(HttpStatusCode.OK)
        }
    }
}
```

**Spring Boot** (`@RestController`):

```kotlin
import java.io.InputStream
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

@RestController
class AudDCallbackController {
    @PostMapping("/audd-callback")
    fun handle(body: InputStream): String {
        onCallback(body.readBytes())
        return "ok"
    }
}
```

**Javalin**:

```kotlin
import io.javalin.Javalin

fun main() {
    Javalin.create { config ->
        config.routes.post("/audd-callback") { ctx -> onCallback(ctx.bodyAsBytes()) }
    }.start(8080)
}
```

### Longpoll

If you can't expose a public callback URL, longpoll instead. AudD still requires a callback URL to be configured for the account (`https://audd.tech/empty/` works as a no-op receiver), and the SDK preflights this for you — pass `LongpollOptions(skipCallbackCheck = true)` to skip if you've already verified.

`streams.longpoll(category)` returns a `LongpollPoll` with three typed flows — `matches`, `notifications`, `errors`. Collect each in its own coroutine:

```kotlin
import io.audd.AudD
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    AudD.fromEnvironment().use { audd ->
        val radioId = 1L // any integer you choose — your handle for this stream
        audd.streams.longpoll(radioId).use { poll ->
            coroutineScope {
                launch { poll.matches.collect { m -> println("${m.song?.artist} — ${m.song?.title}") } }
                launch { poll.notifications.collect { n -> println("notif: ${n.notificationMessage}") } }
                launch { poll.errors.collect { err -> throw err } }
            }
        }
    }
}
```

Each response's events arrive in order: recognitions on `matches`, stream notifications on `notifications`. An event without a song is skipped. The poll advances `since_time` automatically, so the next request asks only for newer events. A response with nothing new and no newer server time (an empty or unreadable body, say) is followed by a wait before the next request: 1 second, doubling up to 30 seconds, and back to none once a response brings something new.

Network errors and HTTP 5xx are retried within the client's `maxRetries` budget (`maxAttempts` on `LongpollConsumer`). Errors are terminal: an error the server returns (an invalid `timeoutSeconds`, say), any other HTTP error, or a network failure that outlasts the retries arrives once on `errors`, the producer stops and all three flows complete. `poll.close()` (or exiting `use { }`) cancels the producer, including a request or a wait in progress; closing the `AudD` client ends its polls too. `matches` buffers without limit and `notifications` keeps the 64 most recent, so a flow you don't collect never holds up the others.

`LongpollOptions` sets `sinceTime` (milliseconds since the epoch), `timeoutSeconds` (how long the server holds each request open while there is nothing new: 1 to 120, default 50) and `skipCallbackCheck`.

`deriveLongpollCategory` is a local computation: `MD5(MD5(api_token) + radio_id)[:9]`. The category alone is sufficient to subscribe — the api_token is never sent over the wire for longpolls.

#### Tokenless consumers

For browser widgets, embedded extensions, or any context where shipping the api_token would leak it: derive the category server-side, ship only the category to the consumer, and have the consumer use `LongpollConsumer`. Same `LongpollPoll` shape as above:

```kotlin
import io.audd.LongpollConsumer
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    // `category` was derived on your server and shared with this process.
    LongpollConsumer(category = "abc123def").use { consumer ->
        consumer.iterate().use { poll ->
            coroutineScope {
                launch { poll.matches.collect { m -> println("${m.song?.artist} — ${m.song?.title}") } }
                launch { poll.notifications.collect { n -> println(n.notificationMessage) } }
                launch { poll.errors.collect { err -> throw err } }
            }
        }
    }
}
```

### Past plays and airplay reports

AudD stores the plays of your streams for 13 months, so you can also read them later, without a server of your own. `streams.plays` goes through all the plays in a time range, as a `Flow`:

```kotlin
import java.time.Instant

val start = Instant.parse("2026-12-20T00:00:00Z")
val end = Instant.parse("2026-12-27T00:00:00Z")

audd.streams.plays(radioId = 42, fromTime = start, toTime = end).collect { play ->
    println("${play.timestamp} ${play.song.artist} — ${play.song.title}")
}
```

A play has everything that a match from a callback has, and also a `playId` and a `startTime`. Code that takes a callback's match works with `play.match`. Leave out the `radioId` to get the plays of all your streams, or pass several IDs as `radioIds = listOf(42, 43)`. Without times, you get the last 24 hours. `playsPage` returns a single page with a `nextCursor`, for example for a web page with a "Next" button.

`streams.report` counts the plays of each song:

```kotlin
for (row in audd.streams.report(start, end, groupBy = "song")) {
    println("${row.plays} ${row.artist} — ${row.title}")
}
```

Without `groupBy`, there's a row for each stream, song and day. The days are in UTC, or in the time zone that you set as `timezone`, for example `Europe/Berlin`. If you set one, let the report begin and end at midnight there, too: otherwise, the first and the last day aren't complete.

`reportFile` gets the report as a CSV or Excel file:

```kotlin
import java.io.File

val file = audd.streams.reportFile(start, end, format = "xlsx")
File(file.filename).writeBytes(file.content)
```

A report can cover up to 93 days, and `plays` any number of days. The first stored plays are from December 19, 2026, and plays are stored only while your account has a callback URL (`https://audd.tech/empty/` is enough). The [docs](https://docs.audd.io/streams#past-plays-and-airplay-reports) have all the fields.

## Custom catalog (advanced)

> **The custom-catalog endpoint is NOT how you submit audio for music recognition.**
> For recognition, use `recognize` (or `recognizeEnterprise` for longer audio files). The custom-catalog endpoint adds songs to your *private* fingerprint database.
> Requires special access — contact api@audd.io. With this access, `recognize` searches your songs instead of our music database.

```kotlin
audd.customCatalog.add(audioId = 42L, source = Source.Url("https://my.song.mp3"))

for (song in audd.customCatalog.list()) {
    println("${song.audioId} ${song.durationMs}")
}

audd.customCatalog.delete(audioId = 42L)
```

The formats and the limits are in the [documentation](https://docs.audd.io/upload_audio_endpoint).

## License

MIT — see [LICENSE](./LICENSE).

## Support

- Documentation: <https://docs.audd.io>
- Tokens: <https://dashboard.audd.io>
- Issues: <https://github.com/AudDMusic/audd-kotlin/issues>
- Email: api@audd.io
