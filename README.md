<p align="center">
  <img src="https://raw.githubusercontent.com/logtide-dev/logtide/main/docs/images/logo.png" alt="LogTide Logo" width="400">
</p>

<h1 align="center">LogTide Kotlin SDK</h1>

<p align="center">
  <a href="https://central.sonatype.com/artifact/io.github.logtide-dev/logtide-core"><img src="https://img.shields.io/maven-central/v/io.github.logtide-dev/logtide-core?color=blue" alt="Maven Central"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License"></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-1.9+-purple.svg" alt="Kotlin"></a>
  <a href="https://github.com/logtide-dev/logtide-sdk-kotlin/releases"><img src="https://img.shields.io/github/v/release/logtide-dev/logtide-sdk-kotlin" alt="Release"></a>
</p>

<p align="center">
  Official Kotlin SDK for <a href="https://logtide.dev">LogTide</a> with automatic batching, retry logic, circuit breaker, query API, live streaming, and middleware support.
</p>

---

## Features

- ✅ **Automatic batching** with configurable size and interval
- ✅ **Retry logic** with exponential backoff
- ✅ **Circuit breaker** pattern for fault tolerance
- ✅ **Max buffer size** with drop policy to prevent memory leaks
- ✅ **Query API** for searching and filtering logs
- ✅ **Live tail** with Server-Sent Events (SSE)
- ✅ **Distributed tracing**: OpenTelemetry preset exporting spans to LogTide, W3C `traceparent` propagation, logs correlated with the active span
- ✅ **AI calls**: OpenAI and Anthropic clients recorded as spans, content off by default
- ✅ **Global metadata** added to all logs
- ✅ **Structured error serialization**
- ✅ **Internal metrics** (logs sent, errors, latency, etc.)
- ✅ **Spring Boot, Ktor middleware** for auto-logging HTTP requests
- ✅ **Full Kotlin coroutines support** with suspend functions

> **Upgrade to 0.11.0.** With a LogTide server, versions 0.9.3 to 0.10.0 delivered no log unless it
> had both a span id and a session id, and versions 0.5.0 to 0.9.1 delivered no log without
> metadata. Version 0.9.2 is not affected.

## Requirements

- JVM 17 or higher
- Kotlin 1.9+ (or Java 17+ for Java interop)
- Gradle or Maven

## Installation

Group `io.github.logtide-dev`, current version `0.11.0`. `logtide-core` has the client; add the
modules you use:

| Artifact          | Contents                                            |
| ----------------- | --------------------------------------------------- |
| `logtide-core`    | `LogTideClient`, scopes, `TraceparentInterceptor`   |
| `logtide-otel`    | OpenTelemetry tracing preset                        |
| `logtide-ai`      | AI calls: OpenAI and Anthropic wrappers, manual spans |
| `logtide-spring`  | Spring Boot `LogTideInterceptor`                    |
| `logtide-ktor`    | Ktor `LogTidePlugin`                                |
| `logtide-jakarta` | Jakarta Servlet `LogTideFilter`                     |
| `logtide-logback` | Logback appender                                    |

### Gradle (Kotlin DSL)

```kotlin
dependencies {
    implementation("io.github.logtide-dev:logtide-core:0.11.0")
    implementation("io.github.logtide-dev:logtide-otel:0.11.0")    // tracing preset
    implementation("io.github.logtide-dev:logtide-spring:0.11.0")  // or -ktor, -jakarta, -logback
}
```

### Gradle (Groovy)

```groovy
dependencies {
    implementation 'io.github.logtide-dev:logtide-core:0.11.0'
    implementation 'io.github.logtide-dev:logtide-otel:0.11.0'
    implementation 'io.github.logtide-dev:logtide-spring:0.11.0'
}
```

### Maven

```xml
<dependency>
    <groupId>io.github.logtide-dev</groupId>
    <artifactId>logtide-core</artifactId>
    <version>0.11.0</version>
</dependency>
<dependency>
    <groupId>io.github.logtide-dev</groupId>
    <artifactId>logtide-otel</artifactId>
    <version>0.11.0</version>
</dependency>
```

## Quick Start

```kotlin
import dev.logtide.sdk.LogTideClient
import dev.logtide.sdk.models.LogTideClientOptions

val client = LogTideClient(
    LogTideClientOptions(
        apiUrl = "http://localhost:8080",
        apiKey = "lp_your_api_key_here"
    )
)

// Send logs
client.info("api-gateway", "Server started", mapOf("port" to 3000))
client.error("database", "Connection failed", RuntimeException("Timeout"))

// Graceful shutdown (also automatic on JVM shutdown)
runBlocking {
    client.close()
}
```

---

## Configuration Options

### Basic Options

| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `apiUrl` | `String` | **required** | Base URL of your LogTide instance |
| `apiKey` | `String` | **required** | Project API key (starts with `lp_`) |
| `batchSize` | `Int` | `100` | Number of logs to batch before sending |
| `flushInterval` | `Duration` | `5.seconds` | Interval to auto-flush logs |

### Advanced Options

| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `maxBufferSize` | `Int` | `20000` | Most logs held while they cannot be sent |
| `maxBufferBytes` | `Long` | 16 MiB | The same limit, in bytes |
| `maxBatchBytes` | `Int` | 5 MiB | Most bytes in one request |
| `maxRetries` | `Int` | `30` | Retries of one batch, about five minutes of outage |
| `retryDelay` | `Duration` | `1.seconds` | First pause, doubling up to 10 seconds; `Retry-After` wins |
| `circuitBreakerThreshold` | `Int` | `5` | Failures before opening the circuit, `0` disables it |
| `circuitBreakerReset` | `Duration` | `10.seconds` | Time before retrying after the circuit opens |
| `requestTimeout` | `Duration` | `30.seconds` | Time given to one request |
| `hostname` | `String?` | the host's own | Host name sent with logs, `""` for none |
| `flushTimeout` | `Duration` | `10.seconds` | Longest wait of `flush` and `close` |
| `enableMetrics` | `Boolean` | `true` | Track internal metrics |
| `debug` | `Boolean` | `false` | Enable debug logging to console |
| `globalMetadata` | `Map<String, Any>` | `emptyMap()` | Metadata added to all logs |

### Example: Full Configuration

```kotlin
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.milliseconds

val client = LogTideClient(
    LogTideClientOptions(
        apiUrl = "http://localhost:8080",
        apiKey = "lp_your_api_key_here",
        
        // Batching
        batchSize = 100,
        flushInterval = 5.seconds,
        
        // Buffer management
        maxBufferSize = 10000,
        
        // Retry with exponential backoff (1s → 2s → 4s)
        maxRetries = 3,
        retryDelay = 1.seconds,
        
        // Circuit breaker
        circuitBreakerThreshold = 5,
        circuitBreakerReset = 30.seconds,
        
        // Metrics & debugging
        enableMetrics = true,
        debug = true,
        
        // Global context
        globalMetadata = mapOf(
            "env" to System.getenv("APP_ENV"),
            "version" to "1.0.0",
            "hostname" to System.getenv("HOSTNAME")
        ),
    )
)
```

---

## Delivery

Logging never blocks on the network. A background thread sends one request at a time, oldest first,
with at most 1000 logs each. While the server is unreachable or answers 408, 429 or 5xx, logs stay
in the buffer and are sent when it comes back. When the buffer is full the oldest are dropped and
counted in `logsDropped`; logging never throws. A batch refused with 400 or 413 is split, so that
only the entries the server will not take are lost.
If two batches of 10 logs or more in a row are refused entirely, the next ones are sent once and dropped, with one
warning, until the server accepts one.

`flush()` waits up to `flushTimeout`, and `flush(timeout)` tells you whether everything went.
Cancelling the coroutine stops the wait, not the delivery. `close()` flushes, then counts what is
left as dropped; the same happens, best effort, when the JVM exits. Spans exported by the preset
follow the same rules.

The buffer is in memory. On Android shutdown hooks do not run and a killed process loses what was
not sent: call `flush()` when the app goes to the background.

---

## Logging Methods

### Basic Logging

```kotlin
client.debug("service-name", "Debug message")
client.info("service-name", "Info message", mapOf("userId" to 123))
client.warn("service-name", "Warning message")
client.error("service-name", "Error message", mapOf("custom" to "data"))
client.critical("service-name", "Critical message")
```

### Error Logging with Auto-Serialization

The SDK automatically serializes `Throwable` objects:

```kotlin
try {
    throw RuntimeException("Database timeout")
} catch (e: Exception) {
    // Automatically serializes error with stack trace
    client.error("database", "Query failed", e)
}
```

Generated log metadata:
```json
{
  "error": {
    "name": "RuntimeException",
    "message": "Database timeout",
    "stack": "..."
  }
}
```

---

## Tracing

### OpenTelemetry preset

The `logtide-otel` module configures the official OpenTelemetry SDK to export spans to LogTide
(`/v1/otlp/traces`, `X-API-Key`) and makes every log captured inside a span carry that span's
`trace_id` and `span_id`.

```kotlin
dependencies {
    implementation("io.github.logtide-dev:logtide-otel:0.11.0")
}
```

```kotlin
import dev.logtide.sdk.otel.LogTideOpenTelemetry

val sdk = LogTideOpenTelemetry.createSdk(
    dsn = "https://lp_your_api_key_here@logs.example.com", // or apiUrl = ..., apiKey = ...
    service = "checkout",
    environment = "production",   // deployment.environment
    release = "1.4.2",            // service.version
    tracesSampleRate = 0.25,      // applies to root spans only
)

// on shutdown
sdk.close()
```

`createSdk` registers the global OpenTelemetry instance and the W3C trace context and baggage
propagators, so instrumentation libraries pick it up. It throws `IllegalStateException` if a global
instance is already set; pass `registerGlobal = false` to skip the registration.

```kotlin
fun createSdk(
    apiUrl: String? = null, apiKey: String? = null, dsn: String? = null,
    service: String, environment: String? = null, release: String? = null,
    tracesSampleRate: Double = 1.0, registerGlobal: Boolean = true,
): OpenTelemetrySdk
```

`LogTideOpenTelemetry.create(...)` (same parameters except `registerGlobal`) still returns a bare
`SdkTracerProvider`, without registering anything global. To wire a provider you built yourself, call
`LogTideOpenTelemetry.install(provider)` and use `LogTideSampler.create(rate)` as its sampler.

Sampling happens once per trace. The rate applies only to roots and is decided by trace id;
children and requests carrying a `traceparent` follow the parent (flag `00` means the spans are not
exported, the logs still are). A kept root with a rate below 1.0 carries `tracestate: ot=th:<threshold>`
so LogTide can scale the counts, and the `tracestate` is passed on to downstream services.

Spans are created with the standard OpenTelemetry API:

```kotlin
val tracer = sdk.getTracer("checkout")
val span = tracer.spanBuilder("charge-card").startSpan()
span.makeCurrent().use {
    client.info("charging card") // carries this span's trace_id and span_id
}
span.end()
```

### Web frameworks

With the preset configured, the Spring Boot interceptor, the Ktor plugin and the Jakarta filter open a
`SERVER` span for each request unless a span is already active (for example from the OpenTelemetry
Java agent). The span is named `{METHOD} {route template}` (`GET /users/{id}`) or just `{METHOD}`
when no route is known, never the raw path. An inbound `traceparent` is the parent, unhandled
exceptions are recorded on the span, and HTTP 5xx marks it as an error. Request logs carry the span's
trace and span ids.

- Spring Boot: the route is the matched handler pattern.
- Ktor: the route is the matched route (`/api/users/{id}`).
- Spring async requests (`Callable`, `DeferredResult`, suspend controllers) and Jakarta `startAsync` requests are one span, ended when the async work completes.
- Jakarta filter: the span is named `{METHOD}`, plus the Spring handler pattern when Spring MVC matched one.

Without the preset these integrations read the inbound `traceparent` and tag the logs with its trace
id; spans are not created.

### Outgoing calls

`TraceparentInterceptor` propagates the trace on OkHttp calls. With the preset configured it opens a
`CLIENT` span per call and sends that span's `traceparent` (with its real sampled flag) and `tracestate`:

```kotlin
val httpClient = OkHttpClient.Builder()
    .addInterceptor(TraceparentInterceptor())
    .build()
```

Without the preset it sends the trace context of the active span or of the current scope. For other
HTTP clients use the matching OpenTelemetry instrumentation library.

### Trace IDs without OpenTelemetry

Trace IDs are 32 lowercase hex characters (W3C format). Set one by hand to correlate logs yourself:

```kotlin
client.setTraceId("4bf92f3577b34da6a3ce929d0e0e4736")

client.info("api", "Request received")
client.info("database", "Querying users")

client.setTraceId(null) // Clear context
```

```kotlin
client.withTraceId("4bf92f3577b34da6a3ce929d0e0e4736") {
    client.info("api", "Processing in context")
}
// Trace ID automatically restored after block

client.withNewTraceId {
    client.info("worker", "Background job started")
}
```

An explicit trace ID wins over the active span, which wins over the scope and the client-level ID.

---

## AI calls

The `logtide-ai` module records calls to language models as spans, so LogTide can show them as
conversations with token counts. It wraps the official clients
`com.openai:openai-java` and `com.anthropic:anthropic-java`, synchronous and asynchronous. Both are
optional: add the one you use yourself. It is tested with openai-java 5.10.0 and anthropic-java 3.26.0.

```kotlin
dependencies {
    implementation("io.github.logtide-dev:logtide-ai:0.11.0")
    implementation("io.github.logtide-dev:logtide-otel:0.11.0")
    implementation("com.openai:openai-java:5.10.0")          // and/or
    implementation("com.anthropic:anthropic-java:3.26.0")
}
```

Initialise the [tracing preset](#opentelemetry-preset) first, then wrap the client. The wrapped client
behaves like the one you pass, which is left untouched. Without the preset nothing is recorded.

```kotlin
import dev.logtide.sdk.ai.AiOptions
import dev.logtide.sdk.ai.withConversation
import dev.logtide.sdk.ai.wrapAnthropic
import dev.logtide.sdk.ai.wrapOpenAI
import dev.logtide.sdk.otel.LogTideOpenTelemetry

LogTideOpenTelemetry.createSdk(dsn = "https://lp_key@logs.example.com", service = "assistant")

val openai = wrapOpenAI(OpenAIOkHttpClient.fromEnv())
val anthropic = wrapAnthropic(AnthropicOkHttpClient.fromEnv(), AiOptions(captureContent = false))

withConversation("chat-42") {
    openai.chat().completions().create(params)
}
```

```java
import dev.logtide.sdk.ai.AiOptions;
import dev.logtide.sdk.ai.LogTideAi;
import dev.logtide.sdk.ai.LogTideAnthropic;
import dev.logtide.sdk.ai.LogTideOpenAI;

OpenAIClient openai = LogTideOpenAI.wrapOpenAI(OpenAIOkHttpClient.fromEnv());
AnthropicClient anthropic =
    LogTideAnthropic.wrapAnthropic(AnthropicOkHttpClient.fromEnv(), new AiOptions(false));

ChatCompletion answer =
    LogTideAi.withConversation("chat-42", () -> openai.chat().completions().create(params));

try (var conversation = LogTideAi.openConversation("chat-42")) {
    anthropic.messages().create(messageParams);
}
```

| Option | Default | Description |
|--------|---------|-------------|
| `captureContent` | `false` | Record messages, system instructions and provider error messages |
| `conversationId` | unset | Conversation of every call of the client; `withConversation` wins over it |
| `provider` | `openai` / `anthropic` | Replaces `gen_ai.provider.name`, for compatible providers |
| `keepClientTelemetry` | `false` | Leave the client's own OpenTelemetry spans on (Anthropic) |

Each span is named `{operation} {model}` and carries the model, token usage (cached tokens included),
finish reasons and, on failure, the error type. With content off no prompt, answer, tool argument or
provider error message leaves the application. With content on, images and files are reduced to their
type and size and their links are removed; embedding input is never recorded.

### Anthropic's own spans

`anthropic-java` has OpenTelemetry spans of its own, on by default. To avoid counting every call
twice, the client returned by `wrapAnthropic` keeps them silent while LogTide is initialised. This is
decided at each call, so you can wrap before initialising; until then the client traces as usual.

It silences all of that client's spans, including the ones for calls LogTide does not record, such as
`countTokens` and batches. Use the unwrapped client for those if you want their spans, or set
`keepClientTelemetry = true` and accept that model calls are counted twice. `openai-java` has no
tracing of its own; if an agent or instrumentation library traces it, turn one of the two off.

### Conversations and parents

A call is a child of the active span, else of the current scope's span, else it starts a new trace.
A call, a stream or a tool runner keeps the conversation and parent it had when you made it, even
when it had none, however late or on whatever thread the request is sent. A message thread and a
client service are used many times, so they take the context of each send. A thread falls back to
the conversation or span it was created in only while that block or span is still open.

In coroutines use `withConversationSuspend`, which follows the coroutine across threads:

```kotlin
withConversationSuspend("chat-42") {
    openai.async().chat().completions().create(params).await()
}
```

`withConversation` is bound to the thread. A call made from a `thenCompose` or from another executor
is outside it: wrap that block again, or set `conversationId` on the wrapper.

### Manual calls

For any other provider, or to record the tools your code runs:

```kotlin
startAiCall(AiCallInfo(provider = "mistral", model = "mistral-large")).use { call ->
    try {
        val result = callTheModel()
        call.recordUsage(AiUsage(inputTokens = result.promptTokens, outputTokens = result.completionTokens))
    } catch (e: Exception) {
        call.recordError(e)
        throw e
    }
}

startAiCall(AiCallInfo(operation = "execute_tool", toolName = "weather")).use { runTheTool() }
```

```java
try (AiCall call = LogTideAi.startAiCall(
        AiCallInfo.builder().provider("mistral").model("mistral-large").build())) {
    call.recordUsage(new AiUsage(120L, 40L));
}
```

### Streams left open

A stream you close early is recorded with what was received, and is not an error. A stream still open
when the tracer provider shuts down, or when the JVM exits, is ended with the time of its last byte
and sent. If you build the tracer provider yourself, add `LogTideOpenTelemetry.openSpansProcessor()`
before your exporter's processor so this also happens on `close()`.

### Limits

- A request that is retried gives one span per attempt: only the last one has tokens, and it carries `http.request.resend_count`.
- A call that is never awaited or read may not be recorded until the SDK shuts down. At most 1000 calls are kept open.
- A process killed without running shutdown hooks sends nothing for open calls: close the SDK first.
- Code inside a tool run by the Anthropic tool runner sees the context of the thread that iterates the runner.
- A tool runner created from a message thread takes the context as a thread does.
- A failure the client raises after the answer has arrived, such as invalid JSON, is not marked on the span.
- WebSocket and realtime APIs, batches and token counting are not recorded.

---

## Query API

Search and retrieve logs programmatically.

### Basic Query

```kotlin
import dev.logtide.sdk.models.QueryOptions
import dev.logtide.sdk.enums.LogLevel
import java.time.Instant
import java.time.temporal.ChronoUnit

val result = client.query(
    QueryOptions(
        service = "api-gateway",
        level = LogLevel.ERROR,
        from = Instant.now().minus(24, ChronoUnit.HOURS),
        to = Instant.now(),
        limit = 100,
        offset = 0
    )
)

println("Found ${result.total} logs")
result.logs.forEach { log ->
    println(log)
}
```

### Full-Text Search

```kotlin
val result = client.query(
    QueryOptions(
        q = "timeout",
        limit = 50
    )
)
```

### Get Logs by Trace ID

```kotlin
val logs = client.getByTraceId("4bf92f3577b34da6a3ce929d0e0e4736")
println("Trace has ${logs.size} logs")
```

---

## Live Streaming (SSE)

Stream logs in real-time using Server-Sent Events.

```kotlin
val cleanup = client.stream(
    onLog = { log ->
        println("[${log.time}] ${log.level}: ${log.message}")
    },
    onError = { error ->
        println("Stream error: ${error.message}")
    },
    filters = mapOf(
        "service" to "api-gateway",
        "level" to "error"
    )
)

// Stop streaming when done
Thread.sleep(60000)
cleanup()
```

---

## Metrics

Track SDK performance and health.

```kotlin
val metrics = client.getMetrics()

println("Logs sent: ${metrics.logsSent}")
println("Logs dropped: ${metrics.logsDropped}")
println("Errors: ${metrics.errors}")
println("Retries: ${metrics.retries}")
println("Avg latency: ${metrics.avgLatencyMs}ms")
println("Circuit breaker trips: ${metrics.circuitBreakerTrips}")

// Get circuit breaker state
println(client.getCircuitBreakerState()) // CLOSED, OPEN, or HALF_OPEN

// Reset metrics
client.resetMetrics()
```

---

## Middleware Integration

LogTide provides ready-to-use middleware for popular frameworks.

### Ktor Plugin

Automatically log HTTP requests and responses in Ktor applications.

Works on Ktor 2.3.x (built against 2.3.13, tested on 2.3.7 and 2.3.13) and on Ktor 3.x (the same jar is tested on 3.6.3; a Ktor 3 project needs Kotlin 2.x itself). Ktor 2.0 to 2.2 are untested.

```kotlin
import dev.logtide.sdk.ktor.LogTidePlugin
import io.ktor.server.application.*

fun Application.module() {
    val apiUrl = "http://localhost:8080"
    val apiKey = "lp_your_api_key_here"
    
    install(LogTidePlugin) {
        serviceName = "ktor-app"

        // Optional configuration
        logErrors = true
        skipHealthCheck = true
        skipPaths = setOf("/metrics", "/internal")

        // Client options
        logtideClientOptions(apiUrl, apiKey) {
            batchSize = 100
            flushInterval = kotlin.time.Duration.parse("5s")
            enableMetrics = true
            globalMetadata = mapOf("env" to "production")
        }
        
        // Enable request/response logging
        logRequests = true // Log incoming requests, e.g., method, path, headers
        logResponses = true // Log outgoing responses stats, e.g., status code, duration
        
        // Customize metadata extraction from calls, e.g., add user ID, session info, etc.
        extractMetadataFromIncomingCall = { call, traceId ->
            mapOf(
                "method" to call.request.httpMethod.value,
                "path" to call.request.uri,
                "remoteHost" to call.request.local.remoteHost,
                "traceId" to traceId
            )
        }
        
        // Customize metadata extraction from responses, e.g., status code, time elapsed, etc.
        extractMetadataFromOutgoingContent = { call, traceId, duration ->
            val statusValue = call.response.status()?.value
            val metadata = mutableMapOf(
                "method" to call.request.httpMethod.value,
                "path" to call.request.uri,
                "status" to (statusValue ?: 0),
                "duration" to (duration ?: 0L),
                "traceId" to traceId
            )
            metadata
        }
        
        // Extract the trace ID from incoming requests. The default reads the W3C
        // traceparent header; return null to generate one. Only used without the
        // OpenTelemetry preset: with it the trace comes from the request's span.
        extractTraceIdFromCall = { call ->
            TraceContext.parseTraceparent(call.request.headers["traceparent"])?.traceId
        }
        
        // Whether to use the default interceptor to propagate trace IDs in call context
        // if you plan to access the client manually in routes
        useDefaultInterceptor = true
    }
}
```

**See full example:** [examples/middleware/ktor/KtorExample.kt](examples/middleware/ktor/KtorExample.kt)

#### Accessing the Client Manually in Ktor

You can access the LogTide client directly in your routes for custom logging:

```kotlin
import dev.logtide.sdk.ktor.LogTideClientKey

routing {
    get("/api/custom") {
        // Get the client from application attributes
        val client = call.application.attributes[LogTideClientKey]

        // Log custom messages
        client.info(
            "my-service",
            "Custom business logic executed",
            mapOf("userId" to 123, "action" to "custom_operation")
        )

        call.respondText("OK")
    }
}
```

### Spring Boot Interceptor

Automatically log HTTP requests and responses in Spring Boot applications.

```kotlin
import dev.logtide.sdk.LogTideClient
import dev.logtide.sdk.spring.LogTideInterceptor
import dev.logtide.sdk.models.LogTideClientOptions
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

@Configuration
class LogTideConfig : WebMvcConfigurer {

    @Bean
    fun logTideClient() = LogTideClient(
        LogTideClientOptions(
            apiUrl = "http://localhost:8080",
            apiKey = "lp_your_api_key_here"
        )
    )

    @Bean
    fun logTideInterceptor(client: LogTideClient) = LogTideInterceptor(
        client = client,
        serviceName = "spring-boot-app",
        logRequests = true,
        logResponses = true,
        skipHealthCheck = true
    )

    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(logTideInterceptor(logTideClient()))
    }
}
```

**See full example:** [examples/middleware/spring-boot/SpringBootExample.kt](examples/middleware/spring-boot/SpringBootExample.kt)

### Jakarta Servlet Filter

Automatically log HTTP requests and responses in Jakarta Servlet applications (Tomcat, Jetty, etc.).

```kotlin
import dev.logtide.sdk.LogTideClient
import dev.logtide.sdk.jakarta.LogTideFilter
import dev.logtide.sdk.models.LogTideClientOptions

// Create client
val client = LogTideClient(
    LogTideClientOptions(
        apiUrl = "http://localhost:8080",
        apiKey = "lp_your_api_key_here"
    )
)

// Create filter
val filter = LogTideFilter(
    client = client,
    serviceName = "servlet-app",
    logRequests = true,
    logResponses = true,
    skipHealthCheck = true
)

// Add to servlet context
servletContext.addFilter("logTide", filter)
```

**Or via web.xml:**
```xml
<filter>
    <filter-name>LogTideFilter</filter-name>
    <filter-class>dev.logtide.sdk.jakarta.LogTideFilter</filter-class>
</filter>
<filter-mapping>
    <filter-name>LogTideFilter</filter-name>
    <url-pattern>/*</url-pattern>
</filter-mapping>
```

**See full example:** [examples/middleware/jakarta-servlet/JakartaServletExample.kt](examples/middleware/jakarta-servlet/JakartaServletExample.kt)

---

## Contributing

Contributions are welcome! Please:

1. Fork the repository
2. Create a feature branch
3. Make your changes
4. Run `./gradlew check` to ensure tests pass
5. Submit a pull request

## License

MIT License - see [LICENSE](LICENSE) for details.

## Links

- [LogTide Website](https://logtide.dev)
- [Documentation](https://logtide.dev/docs/sdks/kotlin/)
- [GitHub Issues](https://github.com/logtide-dev/logtide-sdk-kotlin/issues)
