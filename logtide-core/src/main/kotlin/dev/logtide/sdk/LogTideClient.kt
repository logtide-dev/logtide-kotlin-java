@file:OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
@file:Suppress("unused") // Public API functions may not be used internally

package dev.logtide.sdk

import dev.logtide.sdk.enums.CircuitState
import dev.logtide.sdk.enums.LogLevel
import dev.logtide.sdk.models.*
import dev.logtide.sdk.transport.Delivery
import dev.logtide.sdk.transport.DeliveryOptions
import dev.logtide.sdk.transport.IngestHttp
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.*
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration

/**
 * LogTide Kotlin SDK Client
 *
 * Main client for sending logs to LogTide with automatic batching,
 * retry logic, circuit breaker, and query capabilities.
 */
class LogTideClient(private val options: LogTideClientOptions) {
    companion object {
        private const val MAX_TRACEID_LENGTH = 250
        private const val INGEST_PATH = "/api/v1/ingest"
        private const val MAX_STACK_FRAMES = 100
        private const val MAX_CAUSES = 10
        private val FRAME_STEPS = intArrayOf(MAX_STACK_FRAMES, 50, 25, 10)
        private const val MAX_ENTRY_BYTES = 100 * 1024
        private const val MAX_VALUE = 10 * 1024
        private const val MAX_MESSAGE = 32 * 1024
        private const val ENTRY_OVERHEAD = 512
    }

    // apiUrl is the base URL of the instance; the ingest path is appended
    // here. URLs that already include it are accepted for backward
    // compatibility with configs that worked around the old behaviour.
    private val ingestUrl: String = options.apiUrl.trimEnd('/').let {
        if (it.endsWith(INGEST_PATH)) it else it + INGEST_PATH
    }

    private val logger = LoggerFactory.getLogger(this::class.java)

    private val hostname: String? = Hostname.resolve(options.hostname)

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        // the server takes an absent field, never a null one
        explicitNulls = false
    }

    // the log route of the server does not decompress request bodies
    private val http = IngestHttp(
        ingestUrl, options.apiKey, options.requestTimeout.inWholeMilliseconds, compress = false,
    )

    // the buffer and the thread that sends it
    private val delivery = Delivery<ByteArray>(
        options = DeliveryOptions(
            batchSize = options.batchSize,
            flushIntervalMs = options.flushInterval.inWholeMilliseconds.coerceAtLeast(1),
            maxBufferSize = options.maxBufferSize,
            maxBufferBytes = options.maxBufferBytes,
            maxBatchBytes = options.maxBatchBytes,
            maxRetries = options.maxRetries,
            retryDelayMs = options.retryDelay.inWholeMilliseconds,
            circuitBreakerThreshold = options.circuitBreakerThreshold,
            circuitBreakerResetMs = options.circuitBreakerReset.inWholeMilliseconds,
        ),
        send = { entries -> http.post(body(entries)) },
        sizeOf = { it.size },
        onWarning = { logger.warn("LogTide: {}", it) },
    )

    // Trace ID context (uses shared ThreadLocal from TraceIdContext for coroutine compatibility)
    internal val traceIdContext: ThreadLocal<String?> get() = threadLocalTraceId

    private fun baseRequestBuilder(url: String) = Request.Builder()
        .url(url)
        .header("X-API-Key", options.apiKey)

    private val shutdownHook = thread(start = false) { delivery.close(options.flushTimeout.inWholeMilliseconds) }

    init {
        // best effort: what is buffered when the JVM exits gets one bounded try
        Runtime.getRuntime().addShutdownHook(shutdownHook)

        if (options.debug) {
            logger.debug("Client initialized with apiUrl={}", options.apiUrl)
        }
    }

    // ==================== Trace ID Context ====================

    /**
     * Set trace ID for subsequent logs
     * Automatically validates and normalizes to UUID v4
     */
    fun setTraceId(traceId: String?) {
        traceIdContext.set(normalizeTraceId(traceId))
    }

    /**
     * Get current trace ID
     */
    fun getTraceId(): String? = traceIdContext.get()

    /**
     * Execute function with a specific trace ID context
     */
    fun <T> withTraceId(traceId: String, block: () -> T): T {
        val previousTraceId = traceIdContext.get()
        try {
            traceIdContext.set(normalizeTraceId(traceId)!!)
            return block()
        } finally {
            traceIdContext.set(previousTraceId)
        }
    }

    /**
     * Execute function with a new auto-generated trace ID
     */
    fun <T> withNewTraceId(block: () -> T): T {
        return withTraceId(TraceContext.generateTraceId(), block)
    }

    // ==================== Coroutine-safe Trace ID Methods ====================

    /**
     * Execute suspend function with a specific trace ID context (coroutine-safe)
     *
     * This version properly propagates the trace ID across:
     * - Thread switches during suspension
     * - Child coroutines created with launch/async
     * - Context switches with withContext
     *
     * Example:
     * ```kotlin
     * client.withTraceIdSuspend("my-trace-id") {
     *     // All logs here will have the trace ID
     *     client.info("service", "Starting operation")
     *
     *     // Even in child coroutines
     *     coroutineScope {
     *         launch { client.info("service", "Child operation") }
     *     }
     * }
     * ```
     */
    suspend fun <T> withTraceIdSuspend(traceId: String, block: suspend CoroutineScope.() -> T): T {
        val normalizedTraceId =
            normalizeTraceId(traceId) ?: throw IllegalArgumentException("Invalid trace ID: $traceId")
        return withContext(TraceIdElement(normalizedTraceId)) {
            coroutineScope {
                block()
            }
        }
    }

    /**
     * Execute suspend function with a new auto-generated trace ID (coroutine-safe)
     */
    suspend fun <T> withNewTraceIdSuspend(block: suspend CoroutineScope.() -> T): T {
        return withTraceIdSuspend(TraceContext.generateTraceId(), block)
    }

    /**
     * Get current trace ID (coroutine-safe)
     *
     * Checks both the coroutine context and ThreadLocal for compatibility
     * with both suspend and non-suspend code.
     */
    suspend fun getTraceIdSuspend(): String? {
        return currentCoroutineContext()[TraceIdElement]?.traceId ?: traceIdContext.get()
    }

    // ==================== Logging Methods ====================

    /**
     * Log a custom entry
     */
    fun log(entry: LogEntry) {
        var finalEntry = entry

        // Active-span trace context (resolution order per spec 005 §4:
        // explicit -> active span -> scope -> client context/generation).
        if (finalEntry.traceId == null) {
            ActiveTraceContext.current()?.let { (activeTrace, activeSpan) ->
                finalEntry = finalEntry.copy(
                    traceId = activeTrace,
                    spanId = finalEntry.spanId ?: activeSpan,
                )
            }
        }

        // Merge the current scope (tags, user, breadcrumbs, session, trace
        // context). Runs before trace-id injection so the scope's trace
        // context wins over auto-generation (spec 005 §4).
        ScopeContext.threadLocalScope.get()?.let { scope ->
            finalEntry = scope.applyToEntry(finalEntry)
        }

        // Apply global metadata
        if (options.globalMetadata.isNotEmpty()) {
            // Global metadata is the base; entry-level values win (spec 004 §2)
            val mergedMetadata = options.globalMetadata + (finalEntry.metadata ?: emptyMap())
            finalEntry = finalEntry.copy(metadata = mergedMetadata)
        }

        // The host name, also in the metadata: the server drops the top level field of this route
        if (hostname != null && finalEntry.metadata?.containsKey("hostname") != true) {
            finalEntry = finalEntry.copy(metadata = (finalEntry.metadata ?: emptyMap()) + ("hostname" to hostname))
        }

        // Stamp SDK identity (spec 003 §3); caller-provided value wins
        if (finalEntry.metadata?.containsKey("sdk") != true) {
            finalEntry = finalEntry.copy(
                metadata = (finalEntry.metadata ?: emptyMap()) +
                    mapOf("sdk" to mapOf("name" to SDK_NAME, "version" to SDK_VERSION))
            )
        }

        // beforeSend hook: may mutate or drop the entry. A buggy hook must
        // never lose the entry or raise to the caller.
        options.beforeSend?.let { hook ->
            val result = try {
                hook(finalEntry)
            } catch (hookError: Exception) {
                if (options.debug) {
                    logger.debug("beforeSend raised, keeping entry: ${hookError.message}")
                }
                finalEntry
            }
            finalEntry = result ?: return
        }

        // Sampling (applied after beforeSend, spec 005 §5)
        if (options.sampleRate < 1.0 && Math.random() > options.sampleRate) {
            return
        }

        // Apply trace ID context; outside any trace the entry has none, never a made up one
        if (finalEntry.traceId == null) {
            val contextTraceId = traceIdContext.get() ?: entry.metadata?.get("traceId")?.toString()
            if (contextTraceId != null) finalEntry = finalEntry.copy(traceId = contextTraceId)
        }

        // Serialised here, one by one, so that a bad entry costs only itself
        val bytes = encode(finalEntry)
        if (bytes == null) delivery.drop() else delivery.add(bytes)
    }

    /** The entry as it goes on the wire, trimmed if too large; null if it cannot be written. */
    private fun encode(raw: LogEntry): ByteArray? = try {
        var entry = json.encodeToJsonElement(ServerShape.of(raw)).jsonObject
        hostname?.let { entry = JsonObject(entry + ("hostname" to JsonPrimitive(it))) }
        val bytes = entry.toString().encodeToByteArray()
        if (bytes.size <= MAX_ENTRY_BYTES) bytes else trimmed(entry).toString().encodeToByteArray()
    } catch (e: Exception) {
        null
    } catch (e: StackOverflowError) {
        null
    }

    /**
     * Long values are cut to their start, and the entry says so: strings to
     * about 10 KiB, then harder and harder while the entry is still too large.
     */
    private fun trimmed(entry: JsonObject): JsonObject {
        val metadata = entry["metadata"] as? JsonObject ?: JsonObject(emptyMap())
        val message = entry["message"]?.let { clamp(it, MAX_MESSAGE) }
        fun with(values: Map<String, JsonElement>) = JsonObject(
            entry + buildMap {
                message?.let { put("message", it) }
                put("metadata", JsonObject(values + ("_truncated" to JsonPrimitive(true))))
            }
        )
        fun fits(candidate: JsonObject) = candidate.toString().encodeToByteArray().size <= MAX_ENTRY_BYTES

        for (limit in intArrayOf(MAX_VALUE, MAX_VALUE / 10)) {
            val cut = metadata.mapValues { clamp(it.value, limit) }
            // the outermost frames go first, at every level of the chain
            for (frames in FRAME_STEPS) {
                val shorter = cut.mapValues { (key, value) ->
                    if (key == "exception" && value is JsonObject) shortened(value, frames) else value
                }
                with(shorter).let { if (fits(it)) return it }
                // many small parts add up too: what is still large becomes the start of its text.
                // Not the exception, which the server only reads as an object
                val collapsed = shorter.mapValues { (key, value) ->
                    val text = value.toString()
                    if (key == "exception" || text.length <= limit + ENTRY_OVERHEAD) {
                        value
                    } else {
                        JsonPrimitive(text.take(limit) + "...")
                    }
                }
                with(collapsed).let { if (fits(it)) return it }
            }
        }
        // the rest goes; the exception stays, losing its deepest causes only if it must
        val exception = metadata["exception"]?.let { clamp(it, MAX_VALUE / 10) as? JsonObject }
        if (exception != null) {
            for (causes in MAX_CAUSES downTo 0) {
                for (frames in FRAME_STEPS) {
                    with(mapOf("exception" to shortened(exception, frames, causes))).let { if (fits(it)) return it }
                }
            }
        }
        return with(emptyMap())
    }

    /** [exception] with at most [frames] innermost frames at each level, and at most [causes] causes. */
    private fun shortened(exception: JsonObject, frames: Int, causes: Int = MAX_CAUSES): JsonObject {
        val out = exception.toMutableMap()
        (exception["stacktrace"] as? JsonArray)?.let { out["stacktrace"] = JsonArray(it.take(frames)) }
        val cause = exception["cause"] as? JsonObject
        if (cause != null) {
            if (causes > 0) out["cause"] = shortened(cause, frames, causes - 1) else out.remove("cause")
        }
        return JsonObject(out)
    }

    private fun clamp(value: JsonElement, limit: Int): JsonElement = when {
        value is JsonObject -> JsonObject(value.mapValues { clamp(it.value, limit) })
        value is JsonArray -> JsonArray(value.map { clamp(it, limit) })
        value is JsonPrimitive && value.isString && value.content.length > limit ->
            JsonPrimitive(value.content.take(limit) + "...")
        else -> value
    }

    private fun body(entries: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream(entries.sumOf { it.size + 1 } + 16)
        out.write("{\"logs\":[".toByteArray())
        entries.forEachIndexed { index, entry ->
            if (index > 0) out.write(','.code)
            out.write(entry)
        }
        out.write("]}".toByteArray())
        return out.toByteArray()
    }

    fun metadataOrErrorToMap(metadataOrError: Any?): Map<String, Any>? {
        return when (metadataOrError) {
            is Throwable -> mapOf("exception" to serializeError(metadataOrError))
            is Map<*, *> -> @Suppress("UNCHECKED_CAST") (metadataOrError as Map<String, Any>)
            null -> null
            else -> mapOf("data" to metadataOrError)
        }
    }

    /**
     * Log debug message
     */
    fun debug(service: String, message: String, metadata: Map<String, Any>? = null) {
        log(LogEntry(service, LogLevel.DEBUG, message, metadata = metadata))
    }

    /** Log a debug message using the service configured in the options. */
    fun debug(message: String, metadata: Map<String, Any>? = null) {
        log(LogEntry(requireConfiguredService(), LogLevel.DEBUG, message, metadata = metadata))
    }

    /**
     * Log info message
     */
    fun info(service: String, message: String, metadata: Map<String, Any>? = null) {
        log(LogEntry(service, LogLevel.INFO, message, metadata = metadata))
    }

    /** Log an info message using the service configured in the options. */
    fun info(message: String, metadata: Map<String, Any>? = null) {
        log(LogEntry(requireConfiguredService(), LogLevel.INFO, message, metadata = metadata))
    }

    /**
     * Log warning message
     */
    fun warn(service: String, message: String, metadata: Map<String, Any>? = null) {
        log(LogEntry(service, LogLevel.WARN, message, metadata = metadata))
    }

    /** Log a warn message using the service configured in the options. */
    fun warn(message: String, metadata: Map<String, Any>? = null) {
        log(LogEntry(requireConfiguredService(), LogLevel.WARN, message, metadata = metadata))
    }

    /**
     * Log error message
     * Can accept either metadata map or Throwable
     */
    fun error(service: String, message: String, metadataOrError: Any? = null) {
        val metadata = metadataOrErrorToMap(metadataOrError)
        log(LogEntry(service, LogLevel.ERROR, message, metadata = metadata))
    }

    /** Log an error message using the service configured in the options. */
    fun error(message: String, metadataOrError: Any? = null) {
        val metadata = metadataOrErrorToMap(metadataOrError)
        log(LogEntry(requireConfiguredService(), LogLevel.ERROR, message, metadata = metadata))
    }

    /**
     * Log critical message
     * Can accept either metadata map or Throwable
     */
    fun critical(service: String, message: String, metadataOrError: Any? = null) {
        val metadata = metadataOrErrorToMap(metadataOrError)
        log(LogEntry(service, LogLevel.CRITICAL, message, metadata = metadata))
    }

    /** Log a critical message using the service configured in the options. */
    fun critical(message: String, metadataOrError: Any? = null) {
        val metadata = metadataOrErrorToMap(metadataOrError)
        log(LogEntry(requireConfiguredService(), LogLevel.CRITICAL, message, metadata = metadata))
    }

    private fun requireConfiguredService(): String =
        options.service ?: throw IllegalStateException(
            "No service configured: set LogTideClientOptions.service to call " +
                "log methods with just a message, or pass (service, message)"
        )

    // ==================== Flush & Send ====================

    /**
     * Send what is buffered now, waiting at most [LogTideClientOptions.flushTimeout].
     * Cancelling the coroutine stops the wait, never the delivery.
     */
    suspend fun flush() {
        flush(options.flushTimeout)
    }

    /** [flush] with its own time limit; true when everything buffered has gone or been refused. */
    suspend fun flush(timeout: Duration): Boolean =
        runInterruptible(Dispatchers.IO) { delivery.flush(timeout.inWholeMilliseconds) }

    // ==================== Query API ====================

    /**
     * Query logs with filters
     */
    suspend fun query(options: QueryOptions): LogsResponse = withContext(Dispatchers.IO) {
        val queryParams = buildQueryParams(options)
        val url = HttpUrl.Builder()
            .scheme(this@LogTideClient.options.apiUrl.substringBefore("://"))
            .host(this@LogTideClient.options.apiUrl.substringAfter("://").substringBefore("/"))
            .addPathSegments("api/v1/logs")
            .apply {
                queryParams.forEach { (key, value) ->
                    addQueryParameter(key, value)
                }
            }
            .build()

        val request = baseRequestBuilder(url.toString())
            .get()
            .build()

        val response = httpClient.newCall(request).execute()
        if (!response.isSuccessful) {
            throw IOException("Query failed: HTTP ${response.code}")
        }

        json.decodeFromString(response.body!!.string())
    }

    /**
     * Get logs by trace ID
     */
    suspend fun getByTraceId(traceId: String): List<LogEntry> {
        val response = query(QueryOptions(q = traceId))
        return response.logs.filter { it.traceId == traceId }
    }

    /**
     * Get aggregated statistics
     */
    suspend fun getAggregatedStats(options: AggregatedStatsOptions): AggregatedStatsResponse =
        withContext(Dispatchers.IO) {
            val queryParams = buildStatsParams(options)
            val url = HttpUrl.Builder()
                .scheme(this@LogTideClient.options.apiUrl.substringBefore("://"))
                .host(this@LogTideClient.options.apiUrl.substringAfter("://").substringBefore("/"))
                .addPathSegments("api/v1/logs/aggregated")
                .apply {
                    queryParams.forEach { (key, value) ->
                        addQueryParameter(key, value)
                    }
                }
                .build()

            val request = baseRequestBuilder(url.toString())
                .get()
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                throw IOException("Get stats failed: HTTP ${response.code}")
            }

            json.decodeFromString(response.body!!.string())
        }

    // ==================== Streaming ====================

    /**
     * Stream logs in real-time via Server-Sent Events
     * Returns a cleanup function to stop streaming
     */
    fun stream(
        onLog: (LogEntry) -> Unit,
        onError: ((Throwable) -> Unit)? = null,
        filters: Map<String, String> = emptyMap()
    ): () -> Unit {
        val url = HttpUrl.Builder()
            .scheme(options.apiUrl.substringBefore("://"))
            .host(options.apiUrl.substringAfter("://").substringBefore("/"))
            .addPathSegments("api/v1/logs/stream")
            .apply {
                filters.forEach { (key, value) ->
                    addQueryParameter(key, value)
                }
            }
            .build()

        val request = baseRequestBuilder(url.toString())
            .get()
            .build()

        val eventSource = EventSources.createFactory(httpClient)
            .newEventSource(request, object : EventSourceListener() {
                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    try {
                        val log = json.decodeFromString<LogEntry>(data)
                        onLog(log)
                    } catch (e: Exception) {
                        onError?.invoke(e)
                    }
                }

                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    onError?.invoke(t ?: IOException("Stream failed"))
                }
            })

        return { eventSource.cancel() }
    }

    // ==================== Metrics ====================

    /**
     * Get SDK metrics
     */
    fun getMetrics(): ClientMetrics {
        if (!options.enableMetrics) return ClientMetrics()
        val stats = delivery.snapshot()
        return ClientMetrics(
            logsSent = stats.sent,
            logsDropped = stats.dropped,
            errors = stats.errors,
            retries = stats.retries,
            avgLatencyMs = stats.avgLatencyMs,
            circuitBreakerTrips = stats.circuitBreakerTrips,
        )
    }

    /**
     * Reset SDK metrics
     */
    fun resetMetrics() = delivery.resetStats()

    /**
     * Get circuit breaker state
     */
    fun getCircuitBreakerState(): CircuitState = delivery.snapshot().state

    // ==================== Lifecycle ====================

    /**
     * Flush, waiting at most [LogTideClientOptions.flushTimeout], then stop. What
     * could not be sent is counted as dropped, and so is everything logged later.
     */
    suspend fun close() {
        if (options.debug) {
            logger.debug("Closing client...")
        }

        runInterruptible(Dispatchers.IO) { delivery.close(options.flushTimeout.inWholeMilliseconds) }
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook)
        } catch (_: IllegalStateException) {
            // already shutting down
        }

        http.close()
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
    }

    // ==================== Helper Methods ====================

    internal fun normalizeTraceId(traceId: String?): String? {
        if (traceId == null) return null

        return traceId.ifBlank {
            if (options.debug) {
                logger.error("Invalid trace ID '$traceId', generating a new one")
            }
            TraceContext.generateTraceId()
        }
    }

    /**
     * @see <a href="https://logtide.dev/docs/error-handling/">StructuredException Interface</a>
     */
    private fun serializeError(error: Throwable): Map<String, Any?> {
        // Canonical StructuredException shape (spec 003 §4): the backend's
        // error grouping reads metadata.exception with type/message/language,
        // stacktrace frames of {file, function, line}, and a nested cause chain.
        fun frames(current: Throwable): List<Map<String, Any>> {
            // innermost call first, as the JVM lists them: the server reads the throwing line at index 0
            return current.stackTrace.take(MAX_STACK_FRAMES).map { element ->
                buildMap<String, Any> {
                    put("file", element.fileName ?: "<unknown>")
                    put("function", "${element.className}.${element.methodName}")
                    if (element.lineNumber >= 0) put("line", element.lineNumber)
                }
            }
        }

        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())

        fun serializeRecursive(current: Throwable, depth: Int): Map<String, Any?> {
            visited.add(current)

            val type = current::class.simpleName ?: current.javaClass.name
            return buildMap {
                put("type", type)
                // The backend requires a non-empty message for grouping.
                put("message", current.message?.takeIf { it.isNotBlank() } ?: type)
                put("language", "kotlin")
                put("stacktrace", frames(current))
                if (depth == 0) {
                    put("raw", current.stackTraceToString())
                }
                current.cause?.takeIf { depth < MAX_CAUSES && visited.add(it) }?.let {
                    put("cause", serializeRecursive(it, depth + 1))
                }
            }
        }

        return serializeRecursive(error, depth = 0)
    }

    private fun buildQueryParams(options: QueryOptions): Map<String, String> {
        val params = mutableMapOf<String, String>()
        options.service?.let { params["service"] = it }
        options.level?.let { params["level"] = it.value }
        options.from?.let { params["from"] = it.toString() }
        options.to?.let { params["to"] = it.toString() }
        options.q?.let { params["q"] = it }
        options.limit?.let { params["limit"] = it.toString() }
        options.offset?.let { params["offset"] = it.toString() }
        return params
    }

    private fun buildStatsParams(options: AggregatedStatsOptions): Map<String, String> {
        val params = mutableMapOf<String, String>()
        params["from"] = options.from.toString()
        params["to"] = options.to.toString()
        options.interval?.let { params["interval"] = it }
        options.service?.let { params["service"] = it }
        return params
    }
}
