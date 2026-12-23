# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.11.0] - 2026-12-23

### Upgrade: earlier versions could not deliver logs

A LogTide server refuses a field sent as `null`, and refuses the whole batch for it.

- **0.9.3 to 0.10.0 delivered no log unless it had both a span id and a session id**: the client sent `"span_id": null` and `"session_id": null` for what it did not have. Ordinary logging from these versions never arrived. Spans did
- **0.5.0 to 0.9.1 delivered no log without metadata** (`"metadata": null`), and lost the rest of its batch with it
- 0.9.2 sent neither

Logs lost this way are gone: the client dropped them when the server refused them.

### Fixed

- Absent fields are left out of what is sent. A `null` you put inside metadata is kept, and one at the top of metadata no longer loses the whole entry
- Values the server refuses are made acceptable instead of losing the batch: an empty message, a service over 100 characters, a session id that is not a GUID or a span id that is not 16 hex characters (both moved into the metadata), a time with an offset or without a zone
- Bodies of the log route are no longer compressed: the server does not decompress them
- A refused batch is reported once, with the reason of the server
- A log outside any trace has no `trace_id`; one is no longer made up for each entry
- Stack frames stay innermost first, the throwing line at the top, with the innermost 100 kept, also when an entry is trimmed for size. A chain of causes is cut at 10 levels. Map keys that are not strings are kept as text, byte arrays are described, integers beyond 2^53 are sent as text, and long values are cut at about 10 KiB instead of 1 KiB

- **The SDK could crash an Android app.** While the server was unreachable, the automatic flush threw `CircuitBreakerOpenException` out of a coroutine with no handler. Sending now runs on a thread of its own and throws nothing into the application
- **Logs were lost after a server outage.** The client sent its whole backlog in one request, discarded batches while the circuit breaker was open without counting them, and gave up a batch after 3 retries. Logs are now kept in the buffer and sent in order, at most 1000 per request
- One value that could not be serialised (a cycle, a failing `toString`) lost the whole batch
- A full buffer threw `BufferFullException` into the application
- A request to a server that never answered had no overall timeout

### Changed

- Defaults: `maxBufferSize` 20 000 (was 10 000), `maxRetries` 30 (was 3), `circuitBreakerReset` 10 s (was 30 s). New options: `maxBufferBytes`, `maxBatchBytes`, `flushTimeout`, `requestTimeout`. `circuitBreakerThreshold = 0` disables the breaker
- A full buffer drops the oldest entry. `log` no longer throws `BufferFullException` and `flush` no longer throws `CircuitBreakerOpenException`; `flush(timeout)` returns whether everything went
- New option `hostname` (the host's own name by default, `""` for none), sent with logs and as `host.name` on spans
- A batch refused with 400 or 413 is split, and after two batches of 10 or more refused in full the following ones are sent once and dropped until one is accepted; entries over 100 KiB are trimmed; span bodies over 1 MiB are compressed
- The preset sends spans as OTLP/JSON with the same delivery rules, instead of the OpenTelemetry batch processor and exporter. `LogTideOpenTelemetry.spanMetrics()` reports them
- The added constructor parameters of `LogTideClientOptions` need callers compiled against 0.10 to be recompiled

### Added

- **New module `logtide-ai`**: records calls to language models as spans with the OpenTelemetry GenAI attributes (model, token usage with cached tokens, finish reasons, conversation id, error type). Needs the preset of `logtide-otel`; without it the wrapped clients record nothing
- `wrapOpenAI` for `com.openai:openai-java` (chat completions, responses, completions, embeddings) and `wrapAnthropic` for `com.anthropic:anthropic-java` (messages, stable and beta), synchronous, asynchronous and streaming, including the tool runner and message threads. Both clients are optional dependencies
- `startAiCall` for any other provider and for tool executions, `withConversation` and `withConversationSuspend`
- Content capture is off by default. When on, images and files are reduced to type and size, their links are removed, and each attribute is kept under 10 240 characters
- The client returned by `wrapAnthropic` keeps the client's own OpenTelemetry spans silent while LogTide is initialised, so that a call is not counted twice; `AiOptions.keepClientTelemetry` leaves them on
- Calls still open when the tracer provider shuts down or the JVM exits are ended with what they received
- `ScopeContext.currentOrNull()`, `LogTideOpenTelemetry.tracer()`, `LogTideOpenTelemetry.beforeShutdown()` and `LogTideOpenTelemetry.openSpansProcessor()`

## [0.10.0] - 2026-12-17

### Added

- **`LogTideOpenTelemetry.createSdk`**: same configuration as `create`, returns an `OpenTelemetrySdk` registered as the global OpenTelemetry with the W3C trace context and baggage propagators, so instrumentation libraries pick it up. `registerGlobal = false` skips the registration. `create` is unchanged and still returns a bare `SdkTracerProvider`
- `LogTideOpenTelemetry.install(provider)` wires a provider you built yourself (log correlation and the span hooks below)
- **Server spans in the Spring, Ktor and Jakarta integrations**: with the preset configured and no active span, each request opens a `SERVER` span named `{METHOD} {route template}` (Spring handler pattern, Ktor route), just `{METHOD}` when no route is known. It carries `http.method`, `http.target`, `http.route` and `http.status_code`, continues an inbound `traceparent` and `tracestate`, records exceptions (`exception` event, status ERROR) and marks 5xx as ERROR. Request logs carry its trace and span ids
- **`TraceparentInterceptor` opens a `CLIENT` span** per call when the preset is configured, and sends its `traceparent` with the real sampled flag plus `tracestate`
- `LogTideSampler`: parent-based sampler. The rate applies to roots only and is decided by trace id (keep when the last 56 bits are at or above `ceil((1 - rate) * 2^56)`); a kept root with a rate below 1.0 carries `tracestate: ot=th:<threshold>` so LogTide can scale counts, and children keep it
- Core stays free of OpenTelemetry: `ActiveTraceContext` gained `detailsProvider`, `serverSpanStarter` and `clientSpanStarter` hooks, plus the `ActiveSpan`, `ServerSpan` and `ClientSpan` types and `RequestTracing`
- `Scope.setTraceContext(traceId, spanId, sampled, traceState)`, `Scope.traceSampled()` and `Scope.traceState()`
- `SDK_NAME` and `SDK_VERSION` are public. Spans use the instrumentation scope `logtide-kotlin` with the SDK version

### Changed

- `LogTideOpenTelemetry.create` samples with `LogTideSampler` instead of the ratio sampler. Which traces are kept for a given rate can differ from 0.9
- With the preset configured, the web integrations no longer generate their own trace id: request logs carry the trace and span id of the server span. The legacy `X-Trace-ID` header is only read without the preset
- The Spring interceptor and the Jakarta filter skip error dispatches (`/error`), which belong to the request that failed. Before they logged a second, unrelated request
- `TraceparentInterceptor` sends the real sampled flag (it always sent `01`) and forwards `tracestate`. Without a span, the flag and `tracestate` of the inbound request are used
- The Ktor span is ended by the call pipeline interceptor, which is now always installed. `useDefaultInterceptor = false` still disables the scope and trace id propagation
- Async requests are handled as one request: the Spring interceptor implements `AsyncHandlerInterceptor` and the Jakarta filter checks `isAsyncStarted`. The span, scope and trace id are detached from the first thread when concurrent handling starts, so the next request on that pooled thread gets its own trace; the async dispatch re-attaches the same ones (no second span or "Request started" log) and the request is finished once with the full duration
- The final HTTP status decides whether a server span is an error. Below 500 the `exception` event stays but the span is not ERROR; 5xx, or an escaped error with no mapped status (recorded as 500), is ERROR. Spring `ErrorResponse`/`ResponseStatusException` and `@ResponseStatus` exceptions that escape to the container count as their 4xx. A client that goes away (`ClientAbortException`, `AsyncRequestNotUsableException`, cancellation) is recorded but never ERROR and gets no status. In Ktor the span now ends when the response is sent, so StatusPages and the engine's own 400/404 answers decide the status and the duration covers them
- Ktor: the request context (span, scope, trace id) is installed through a forwarding dispatcher. With an unchanged dispatcher, a handler that suspended and resumed on another thread left its span current on a pooled thread, so the next request joined that trace
- Ktor: supported versions are 2.3.x (built against 2.3.13, tested on 2.3.7 and 2.3.13) and 3.x (the 0.10.0 jar built against Ktor 2 is tested on 3.6.3). The route is read by name at runtime because Ktor 3 renamed the routing event and the `Route` class; if it cannot be read the span is named by the method only. `./gradlew check` runs the tracing tests of the compiled jar on a Ktor 3 server (`logtide-ktor/ktor3-compat`)
- README documents the preset and the integrations, lists the real artifact ids at 0.10.0, and no longer uses made up trace ids or `X-Trace-ID`

### Security

- `logtide-otel`: OpenTelemetry 1.44.1 to 1.69.0. 1.44.1 is affected by GHSA-ccrj-gw8r-854m (quadratic CPU in W3C `tracestate` parsing, fixed in 1.67.0) and GHSA-rcgg-9c38-7xpx (unbounded allocation in W3C baggage parsing, fixed in 1.62.0). Both are reachable from an inbound `traceparent`/`tracestate`/`baggage` header, and `opentelemetry-api` is exposed as an `api` dependency of the module
- `logtide-otel`: the OTLP exporter now sends with the JDK HTTP client (`opentelemetry-exporter-sender-jdk`) and the OkHttp sender is excluded. OpenTelemetry 1.67+ depends on OkHttp 5, which would replace the OkHttp 4.12 that `logtide-core` is built against. No other module's runtime dependencies changed
- Nothing else that is published has a known advisory: the runtime dependencies of `logtide-core`, `-spring`, `-ktor`, `-jakarta` and `-logback` are clean. Spring, Ktor, Servlet and Logback are `compileOnly`, so users keep their own versions
- Build and test dependencies only (not shipped): Spring Boot 3.5.16 / Spring Framework 6.2.19, Ktor 2.3.13, Logback 1.5.38. The Spring module now compiles against `spring-webmvc` and the Servlet API instead of the whole Boot web starter, which removes Tomcat and Jackson from its build classpath. The modules still compile and pass their tests against Spring Boot 3.2.0, Ktor 2.3.7 and Logback 1.4.14

## [0.9.8] - 2026-06-11

### Added

- `TraceparentInterceptor`: OkHttp interceptor injecting the W3C `traceparent` header on outbound requests (active OTel span → scope trace context; no-op otherwise)
- `Scope.traceContext()` getter

## [0.9.7] - 2026-06-11

### Added

- **New module `logtide-otel`**: OpenTelemetry tracing preset (`LogTideOpenTelemetry.create`) — one call configures the official OTel SDK to export spans to LogTide (`/v1/otlp/traces`, `X-API-Key`) with `service.name`/`deployment.environment`/`service.version` resource identity and a parent-based `tracesSampleRate` sampler
- **Active-span log correlation**: entries captured inside an active OTel span automatically carry its `trace_id`/`span_id` (`ActiveTraceContext` pluggable lookup in core; resolution order: explicit → active span → scope → client context)

## [0.9.6] - 2026-06-11

### Added

- `LogTideClientOptions.beforeSend`: hook called before buffering — mutate the entry or return `null` to drop it. A raising hook never loses the entry
- `LogTideClientOptions.sampleRate` (0.0–1.0, default 1.0): per-entry sampling applied after `beforeSend`

## [0.9.5] - 2026-06-11

### Changed

- A `Retry-After` header on retryable responses now overrides the computed backoff delay (`HttpStatusException.retryAfterMs`)

## [0.9.4] - 2026-06-11

### Added

- Per-request scope isolation in the Ktor plugin: the default interceptor now activates a per-request `Scope` (coroutine-safe) alongside the trace-id element — breadcrumbs/user/tags set inside a handler stay local to that request, and the scope carries the request's trace context
- `ScopeContext.asContextElement(scope)` for custom coroutine-based middleware

## [0.9.3] - 2026-06-11

### Added

- **Scope API**: per-request/per-task context — `Scope`, `ScopeContext`, `withScope { }`, coroutine-safe `withScopeSuspend { }`, `LogTideUser`, `Breadcrumb`. Scope state (tags, extras, user, breadcrumbs ring buffer, session, trace context) is merged into every captured entry; entry-level values win
- `LogEntry.spanId` and `LogEntry.sessionId`, serialized as top-level `span_id` / `session_id`
- Per-request scope isolation in the Spring interceptor and Jakarta filter: breadcrumbs/user/tags set inside a request stay local to it, and request logs inherit the request's trace context

### Fixed

- Global metadata no longer overrides entry-level metadata on key collision (entry wins, per the cross-SDK contract)

## [0.9.2] - 2026-06-11

### Added

- DSN support: `LogTideClientOptions.fromDsn("https://lp_key@host[/path]") { ... }` plus `Dsn.parse` and `DsnParseException`. A malformed DSN throws at init time
- `LogTideClientOptions.service`: configure the service once and call log methods with just the message — `client.info("user logged in")`, `client.error("boom", exc)`. The legacy `(service, message)` overloads keep working
- Every entry now carries `metadata.sdk = {"name": "logtide-kotlin", "version": ...}` (caller-provided `sdk` key wins)

## [0.9.1] - 2026-06-11

### Added

- **New module `logtide-logback`**: a Logback appender (`dev.logtide.sdk.logback.LogTideAppender`) so existing SLF4J/Logback logging flows to LogTide via XML config or an injected shared client. Maps levels, turns MDC and SLF4J 2.x key/value pairs into metadata, promotes the `trace_id` MDC key to the top-level trace id, and serializes throwables to the canonical structured exception format

- W3C Trace Context support: `TraceContext` object with `parseTraceparent`, `formatTraceparent`, `generateTraceId`, `generateSpanId`, `resolveTraceId`
- Spring, Ktor and Jakarta integrations now resolve the inbound trace context per the W3C spec: `traceparent` header first, legacy `X-Trace-ID` as deprecated fallback, otherwise a new W3C trace ID is generated
- `HttpStatusException` carrying the response status code

### Changed

- **Breaking:** exceptions passed to `error`/`critical` are now serialized under the canonical `metadata.exception` key (was `metadata.error`), matching the platform's structured exception contract so server-side error grouping and fingerprinting work. Frames are now built from `Throwable.stackTrace` (no string parsing), a null exception message falls back to the type name, and the raw stack trace is included once at the top level
- Auto-generated trace IDs are now 32-char lowercase-hex W3C IDs instead of UUIDs
- Client errors (4xx except 408/429) are no longer retried: the batch is dropped after the first attempt instead of burning the full retry budget
- The per-log "No trace ID provided" warning has been removed (debug-level only now)

## [0.9.0] - 2026-06-11

### Fixed

- Logs are now sent to `POST {apiUrl}/api/v1/ingest` instead of `POST {apiUrl}`. `apiUrl` is documented as the base URL of the instance, so with the documented configuration every batch was posted to the root path and ingestion failed. URLs that already include `/api/v1/ingest` keep working (the path is not duplicated)

## [0.8.4] - 2026-03-19

### Fixed

- `printVersion` Gradle task now correctly reads version from `gradle.properties` instead of the root project (which defaulted to `unspecified`), fixing CI publish pipeline version check

## [0.5.0] - 2026-03-19

### Added

- **Multi-module Project Structure**: Project split into separate modules
  - `logtide-core`: Core SDK functionality
  - `logtide-ktor`: Ktor integration
  - `logtide-spring`: Spring Boot integration
  - `logtide-jakarta`: Jakarta Servlet integration
- **Jakarta Servlet Middleware**: Servlet filter with automatic request/response logging
- **Spring Boot Middleware**: Spring Boot interceptor with automatic request/response logging
- **Maven Publishing Automation**: Automated publishing with automatic releases and conditional signing
- **Gradle Convention Plugin**: Shared configuration plugin across modules
- **GitHub Templates**: Bug report and feature request issue templates

### Changed

- **Renamed LogWard → LogTide**: All classes and packages have been renamed (**breaking change**)
- Flush mechanism refactored to use Kotlin coroutines
- Trace ID validation now accepts non-UUID identifiers
- Serializers moved to `dev.logtide.sdk.serializers` package
- Replaced `println` statements with `logger.info` calls in middleware components
- Build configuration migrated to `projectGroup` and `projectVersion` from `gradle.properties`
- Ktor plugin now uses `LogTideClientOptions` for configuration
- README updated with logo, badges, and improved structure

### Removed

- `autoTraceId` option removed from `LogTideClientOptions`
- `checkVersionTag` task removed from build configuration

### Fixed

- Trace ID propagation in coroutine child scopes
- `currentTraceId` now uses `currentCoroutineContext` for correct retrieval
- Kotlin JVM plugin properly applied in `build.gradle.kts`

## [0.4.0] - 2026-01-02

### Added

- **Comprehensive Test Suite**: Significantly expanded test coverage from ~30% to ~75-80%
  - `LogWardClientOptionsTest`: 23 tests for configuration validation
  - `ExceptionTest`: 16 tests for exception hierarchy
  - `LogWardClientHttpTest`: 21 tests for HTTP flush/retry/circuit breaker with MockWebServer
  - `TraceIdContextTest`: 24 tests for coroutine-safe trace ID propagation
  - `ModelsSerializationTest`: 22 tests for JSON serialization
- **Middleware Testing**: Full test coverage for all framework integrations
  - `LogWardPluginTest`: 19 tests for Ktor middleware
  - `LogWardInterceptorTest`: 18 tests for Spring Boot interceptor
  - `LogWardFilterTest`: 25 tests for Jakarta Servlet filter

### Fixed

- Test dependencies now properly configured for runtime (`slf4j-api`, `slf4j-simple`)
- Framework test dependencies added (`ktor-server-test-host`, `spring-test`, `jakarta.servlet-api`)

### Changed

- Total test count increased from ~24 to ~192
- All middleware components now have dedicated unit and integration tests

## [0.3.0] - 2025-12-22

### Added

- **Coroutine-safe Trace ID**: Full support for Kotlin coroutines with proper trace ID propagation
  - `TraceIdElement`: A `CopyableThreadContextElement` that propagates trace ID across thread switches
  - `withTraceIdSuspend(traceId, block)`: Execute suspend function with coroutine-safe trace ID
  - `withNewTraceIdSuspend(block)`: Generate new trace ID for suspend functions
  - `getTraceIdSuspend()`: Get current trace ID from coroutine context
  - `currentTraceId()`: Top-level suspend function to get trace ID anywhere
- **Automatic Ktor Coroutine Integration**: Trace ID is now automatically propagated in all Ktor route coroutines
  - Uses `ApplicationCallPipeline.Call` intercept to wrap requests with `TraceIdElement`
  - No manual wrapping needed - just use the LogTide client in your routes
  - Trace ID from `X-Trace-ID` header or auto-generated UUID

### Changed

- Trace ID ThreadLocal is now shared across the SDK for consistency
- Ktor plugin now always generates a trace ID (from header or new UUID)
- Response logging includes trace ID in metadata

### Fixed

- Trace ID no longer gets lost when coroutines switch threads
- Trace ID properly propagates to child coroutines (launch/async)
- Nested trace ID contexts now restore correctly

## [0.2.0] - 2025-11-24

### Added

- **Middleware Examples**: Complete examples for all middleware integrations
  - Ktor plugin example with automatic and manual logging (`examples/middleware/ktor/KtorExample.kt`)
  - Spring Boot interceptor example (`examples/middleware/spring-boot/SpringBootExample.kt`)
  - Jakarta Servlet filter example with Jetty (`examples/middleware/jakarta-servlet/JakartaServletExample.kt`)
- **Manual Client Access**: `LogTideClientKey` for accessing LogTide client in Ktor routes
  - Access client via `call.application.attributes[LogTideClientKey]`
  - Enables custom logging alongside automatic HTTP logging
- **Initialization Logging**: Info logs when middleware is initialized
  - Ktor Plugin shows configuration summary on startup
  - Spring Boot Interceptor displays service configuration
  - Jakarta Servlet Filter outputs initialization details
- **Enhanced Documentation**:
  - README updated with middleware integration section
  - Manual client access examples
  - Complete usage guides for all frameworks

### Changed

- Ktor plugin now stores client in application attributes for manual access
- Improved middleware documentation with practical examples

## [0.1.0] - 2025-11-22

### Added

- Initial release of LogTide Kotlin SDK
- Automatic batching with configurable size and interval
- Retry logic with exponential backoff
- Circuit breaker pattern for fault tolerance
- Max buffer size with drop policy
- Query API for searching and filtering logs
- Live tail with Server-Sent Events (SSE)
- Trace ID context for distributed tracing
- Global metadata support
- Structured error serialization
- Internal metrics tracking
- Logging methods: debug, info, warn, error, critical
- Thread-safe operations with ThreadLocal trace context
- Graceful shutdown with JVM shutdown hook
- Kotlin coroutines support for async operations
- Full Kotlin idioms: data classes, inline functions, DSL builder

[0.8.4]: https://github.com/logtide-dev/logtide-sdk-kotlin/releases/tag/v0.8.4
[0.5.0]: https://github.com/logtide-dev/logtide-sdk-kotlin/releases/tag/v0.5.0
[0.4.0]: https://github.com/logtide-dev/logtide-sdk-kotlin/releases/tag/v0.4.0
[0.3.0]: https://github.com/logtide-dev/logtide-sdk-kotlin/releases/tag/v0.3.0
[0.2.0]: https://github.com/logtide-dev/logtide-sdk-kotlin/releases/tag/v0.2.0
[0.1.0]: https://github.com/logtide-dev/logtide-sdk-kotlin/releases/tag/v0.1.0
