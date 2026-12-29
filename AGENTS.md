# AGENTS.md

This repository is the official Kotlin SDK for the AudD music recognition API, published on Maven Central as `io.audd:audd-kotlin`. It is coroutine-based (Ktor client, kotlinx.serialization) and wraps the API (`https://api.audd.io/`, `https://enterprise.audd.io/`): recognition, enterprise recognition of long files, streams and longpoll, custom catalog uploads.

## Layout

All sources are in `src/main/kotlin/io/audd/`:

- `AudD.kt`: the client (`recognize`, `recognizeEnterprise`, the `streams`, `customCatalog` and `advanced` namespaces)
- `Models.kt`, `Decode.kt`: response models and lenient decoding
- `Errors.kt`: the `AudDException` hierarchy
- `Streams.kt`, `StreamHistory.kt`, `LongpollConsumer.kt`: streams, stored plays and airplay reports, longpoll
- `CustomCatalog.kt`, `Advanced.kt`, `Helpers.kt`: custom catalog, the `advanced` namespace, helpers
- `HttpClient.kt`, `RetryPolicy.kt`, `Source.kt`: transport, retry classes, sources
- `UserAgent.kt`: `SDK_VERSION`
- `src/test/kotlin/io/audd/`: JUnit 5 tests; HTTP goes to Ktor's `MockEngine`
- `ContractTest.kt`: response parsing checked against fixtures from AudDMusic/audd-openapi
- `examples/`: runnable programs

## Commands

What CI runs (`.github/workflows/ci.yml`, JDK 17 and 21):

```sh
./gradlew --no-daemon build
```

A second CI job runs the tests against the newest Ktor 3 release:

```sh
./gradlew --no-daemon test -PktorTestVersion=3.+
```

Contract tests (`.github/workflows/contract.yml`) need a checkout of https://github.com/AudDMusic/audd-openapi:

```sh
AUDD_OPENAPI_FIXTURES=../audd-openapi/fixtures ./gradlew --no-daemon test --tests '*Contract*'
```

The build compiles with a JDK 21 toolchain for JVM 11, Kotlin language and API version 1.9 (`build.gradle.kts`).

## Tests and the live API

- Tests must not call the live API. Use Ktor's `MockEngine`, as the tests in `src/test/kotlin/io/audd/` do.
- Never put a real API token in code, tests, fixtures or docs. Use `your-api-token`.

## Conventions a change must keep

- A successful response never throws because a field is absent or has a different type than expected: values degrade to `null` and the rest of the result survives. Exceptions come only from `status: error` responses, undecodable JSON, transport failures and invalid caller input. `MissingFieldToleranceTest.kt` covers this; extend it when you add a field.
- `recognize` returns `null` when the request succeeded and no song matched. That is not an error.
- Type names use `AudD` casing (`AudD`, `AudDException`, `AudDEvent`), never `Audd`.
- Models keep `extras` for server fields outside the typed surface; calls take `extraParameters` for form fields the typed parameters don't cover.
- Retries follow the classes in the README's Configuration section: `RECOGNITION` calls are retried only when no connection could be made and after a 5xx, and `customCatalog.add` (`CRITICAL`) is never retried.
- `onEvent` events never carry the API token or the request bytes.
- README.md is the full reference. Update it when the public API changes.
- The version is in `build.gradle.kts` and `UserAgent.kt`. Pushing a `v*` tag runs `.github/workflows/release.yml`, which publishes to Maven Central. Don't tag or publish unless asked.

## Using this SDK in another project

```kotlin
implementation("io.audd:audd-kotlin:1.7.0")
```

From the README:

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

- `AudD.fromEnvironment()` reads the token from `AUDD_API_TOKEN`. Get a token at https://dashboard.audd.io.
- For long files (full songs, videos, broadcasts, DJ sets) use the enterprise endpoint. It counts one request per 12 seconds of audio, so always pass `limit` while developing:

  ```kotlin
  val matches = audd.recognizeEnterprise(Source.FilePath(File("/full-show.mp3")), limit = 1)
  ```

- Full docs: https://docs.audd.io/sdks/kotlin (markdown: https://docs.audd.io/sdks/kotlin.md). Guide for agents adding AudD to a project: https://docs.audd.io/AGENTS.md
