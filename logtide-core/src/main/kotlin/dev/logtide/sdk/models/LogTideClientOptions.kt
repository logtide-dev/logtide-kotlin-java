package dev.logtide.sdk.models

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Configuration options for LogTide client
 */
data class LogTideClientOptions(
    var apiUrl: String,
    var apiKey: String,
    var batchSize: Int = 100,
    var flushInterval: Duration = 5.seconds,
    var maxBufferSize: Int = 20_000,
    var maxRetries: Int = 30,
    var retryDelay: Duration = 1.seconds,
    var circuitBreakerThreshold: Int = 5,
    var circuitBreakerReset: Duration = 10.seconds,
    var enableMetrics: Boolean = true,
    var debug: Boolean = false,
    var globalMetadata: Map<String, Any> = emptyMap(),
    var service: String? = null,
    /** Hook called before buffering: mutate the entry or return null to drop it. */
    var beforeSend: ((LogEntry) -> LogEntry?)? = null,
    /** Per-entry sampling rate in [0.0, 1.0], applied after beforeSend. */
    var sampleRate: Double = 1.0,
    /** Most bytes of serialised entries held while they cannot be sent. */
    var maxBufferBytes: Long = 16L * 1024 * 1024,
    /** Most bytes in one request body. */
    var maxBatchBytes: Int = 5 * 1024 * 1024,
    /** How long `flush` and `close` wait at most. */
    var flushTimeout: Duration = 10.seconds,
    /** Time given to one request, connection and answer included. */
    var requestTimeout: Duration = 30.seconds,
    /** Host name sent with every entry: the host's own when null, none when empty. */
    var hostname: String? = null,
) {
    companion object {
        /**
         * Build options from a DSN (spec 002 §3):
         * `https://lp_key@host[/base-path]`.
         */
        fun fromDsn(
            dsn: String,
            block: LogTideClientOptionsBuilder.() -> Unit = {}
        ): LogTideClientOptions {
            val parts = dev.logtide.sdk.Dsn.parse(dsn)
            return LogTideClientOptionsBuilder().apply {
                apiUrl = parts.apiUrl
                apiKey = parts.apiKey
                block()
            }.build()
        }
    }

    init {
        require(apiUrl.isNotBlank()) { "apiUrl cannot be blank" }
        require(apiKey.isNotBlank()) { "apiKey cannot be blank" }
        require(batchSize > 0) { "batchSize must be positive" }
        require(maxBufferSize > 0) { "maxBufferSize must be positive" }
        require(maxRetries >= 0) { "maxRetries must be non-negative" }
        require(circuitBreakerThreshold >= 0) { "circuitBreakerThreshold must be non-negative" }
        require(maxBufferBytes > 0) { "maxBufferBytes must be positive" }
        require(maxBatchBytes > 0) { "maxBatchBytes must be positive" }
        require(sampleRate in 0.0..1.0) { "sampleRate must be between 0.0 and 1.0" }
    }
    
    @Deprecated("Use flushInterval property with Duration", ReplaceWith("flushInterval.inWholeMilliseconds"))
    val flushIntervalMs: Long get() = flushInterval.inWholeMilliseconds
    
    @Deprecated("Use retryDelay property with Duration", ReplaceWith("retryDelay.inWholeMilliseconds"))
    val retryDelayMs: Long get() = retryDelay.inWholeMilliseconds
    
    @Deprecated("Use circuitBreakerReset property with Duration", ReplaceWith("circuitBreakerReset.inWholeMilliseconds"))
    val circuitBreakerResetMs: Long get() = circuitBreakerReset.inWholeMilliseconds
}

/**
 * DSL builder for LogTideClientOptions
 */
class LogTideClientOptionsBuilder {
    var apiUrl: String = ""
    var apiKey: String = ""
    var batchSize: Int = 100
    var flushInterval: Duration = 5.seconds
    var maxBufferSize: Int = 20_000
    var maxRetries: Int = 30
    var retryDelay: Duration = 1.seconds
    var circuitBreakerThreshold: Int = 5
    var circuitBreakerReset: Duration = 10.seconds
    var enableMetrics: Boolean = true
    var debug: Boolean = false
    var globalMetadata: Map<String, Any> = emptyMap()
    var service: String? = null
    var beforeSend: ((LogEntry) -> LogEntry?)? = null
    var sampleRate: Double = 1.0
    var maxBufferBytes: Long = 16L * 1024 * 1024
    var maxBatchBytes: Int = 5 * 1024 * 1024
    var flushTimeout: Duration = 10.seconds
    var requestTimeout: Duration = 30.seconds
    var hostname: String? = null

    fun build(): LogTideClientOptions = LogTideClientOptions(
        apiUrl = apiUrl,
        apiKey = apiKey,
        batchSize = batchSize,
        flushInterval = flushInterval,
        maxBufferSize = maxBufferSize,
        maxRetries = maxRetries,
        retryDelay = retryDelay,
        circuitBreakerThreshold = circuitBreakerThreshold,
        circuitBreakerReset = circuitBreakerReset,
        enableMetrics = enableMetrics,
        debug = debug,
        globalMetadata = globalMetadata,
        service = service,
        beforeSend = beforeSend,
        sampleRate = sampleRate,
        maxBufferBytes = maxBufferBytes,
        maxBatchBytes = maxBatchBytes,
        flushTimeout = flushTimeout,
        requestTimeout = requestTimeout,
        hostname = hostname,
    )
}

/**
 * Create LogTideClient with DSL configuration
 */
fun logTideClient(block: LogTideClientOptionsBuilder.() -> Unit): LogTideClientOptions {
    return LogTideClientOptionsBuilder().apply(block).build()
}
