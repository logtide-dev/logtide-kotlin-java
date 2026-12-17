@file:OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
@file:Suppress("Unused")

package dev.logtide.sdk.ktor

import dev.logtide.sdk.LogTideClient
import dev.logtide.sdk.RequestTrace
import dev.logtide.sdk.RequestTracing
import dev.logtide.sdk.Scope
import dev.logtide.sdk.ScopeContext
import dev.logtide.sdk.TraceContext
import dev.logtide.sdk.TraceIdElement
import dev.logtide.sdk.models.LogTideClientOptions
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.request.*
import io.ktor.server.routing.Route
import io.ktor.server.routing.Routing
import io.ktor.util.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.ContinuationInterceptor

/**
 * AttributeKey to access the LogTide client instance
 *
 * Use this to manually log messages from your routes:
 * ```kotlin
 * val client = call.application.attributes[LogTideClientKey]
 * client.info("my-service", "Custom log message")
 * ```
 */
val LogTideClientKey = AttributeKey<LogTideClient>("LogTideClient")

/**
 * AttributeKey for trace ID propagation in coroutines
 */
private val TraceIdAttributeKey = AttributeKey<String>("LogTideTraceId")

private val RequestTraceKey = AttributeKey<RequestTrace>("LogTideRequestTrace")
private val RequestScopeKey = AttributeKey<Scope>("LogTideRequestScope")
private val RequestFailureKey = AttributeKey<Throwable>("LogTideRequestFailure")
/** Same threads and dispatch rules as [delegate], but a different dispatcher instance. */
private class ForwardingDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
    override fun isDispatchNeeded(context: kotlin.coroutines.CoroutineContext): Boolean =
        delegate.isDispatchNeeded(context)

    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) =
        delegate.dispatch(context, block)

    override fun toString(): String = delegate.toString()
}

private val RequestFinishedKey = AttributeKey<AtomicBoolean>("LogTideRequestFinished")

/**
 * Status, exception and end of the server span, once per call. Runs when the
 * response has been sent, so the status is the final one (StatusPages and the
 * engine's own error answers included).
 */
private fun finishRequestTrace(call: ApplicationCall) {
    val trace = call.attributes.getOrNull(RequestTraceKey) ?: return
    val done = call.attributes.getOrNull(RequestFinishedKey) ?: return
    if (!done.compareAndSet(false, true)) return
    trace.complete(
        call.response.status()?.value,
        call.attributes.getOrNull(RequestFailureKey),
        escaped = false,
    )
    trace.end()
}

/**
 * Route template of a Ktor route (`/users/{id}`): constant and parameter
 * segments only, without method, header or query selectors.
 */
private fun routeTemplate(route: Route): String? {
    val segments = ArrayDeque<String>()
    var current: Route? = route
    while (current != null) {
        val text = current.selector.toString()
        if (text.isNotEmpty() && text != "/" && !text.startsWith("(") && !text.startsWith("[")) {
            segments.addFirst(text.trim('/'))
        }
        current = current.parent
    }
    val path = segments.filter { it.isNotEmpty() }.joinToString("/")
    return if (path.isEmpty()) null else "/$path"
}

/**
 * Ktor plugin for automatic HTTP request/response logging
 *
 * With the OpenTelemetry preset (`logtide-otel`) configured, each request gets
 * a SERVER span named `{METHOD} {route template}` (just `{METHOD}` when no
 * route matched) unless a span is already active, and request logs carry its
 * trace and span ids.
 *
 * Example usage:
 * ```kotlin
 * fun Application.module() {
 *     install(LogTidePlugin) {
 *         apiUrl = "http://localhost:8080"
 *         apiKey = "lp_your_key"
 *         serviceName = "ktor-app"
 *     }
 *
 *     // Access the client manually in your routes
 *     routing {
 *         get("/api/custom") {
 *             val client = call.application.attributes[LogTideClientKey]
 *             client.info("my-service", "Custom log message")
 *             call.respondText("OK")
 *         }
 *     }
 * }
 * ```
 */
class LogTidePluginConfig {
    var serviceName: String = "ktor-app"
    var logErrors: Boolean = true
    var skipHealthCheck: Boolean = true
    var skipPaths: Set<String> = emptySet()

    internal lateinit var clientOptions: LogTideClientOptions

    // Forward all LogTideClientOptions
    fun logtideClientOptions(
        apiUrl: String,
        apiKey: String,
        block: LogTideClientOptions.() -> Unit = { this.apiUrl = apiUrl; this.apiKey = apiKey }
    ) {
        if (!::clientOptions.isInitialized) {
            clientOptions = LogTideClientOptions(apiUrl, apiKey)
        }
        clientOptions = clientOptions.apply {
            block()
        }
    }

    /**
     *   Whether to log incoming requests' metadata
     */
    var logRequests: Boolean = true

    /**
     *  Extract metadata from the outgoing response.
     *  By default, includes: method, path, remoteHost, and traceId.
     *
     *  @param call The incoming application call
     *  @param traceId The extracted or generated trace ID for the call
     *
     *  @return A map of metadata key-value pairs
     */
    var extractMetadataFromIncomingCall: (ApplicationCall, String) -> Map<String, Any> =
        { call, traceId ->
            mapOf(
                "method" to call.request.httpMethod.value,
                "path" to call.request.uri,
                "remoteHost" to call.request.local.remoteHost,
                "traceId" to traceId
            )
        }

    /**
     *  Whether to log outgoing responses' metadata
     */
    var logResponses: Boolean = true

    /**
     *  Extract metadata from the outgoing response.
     *  By default, includes: method, path, status, duration (time elapsed), and traceId.
     *
     *  @param call The outgoing application call
     *  @param traceId The extracted or generated trace ID for the call
     *  @param duration The duration in milliseconds taken to process the call
     *
     *  @return A map of metadata key-value pairs
     */
    var extractMetadataFromOutgoingContent: (ApplicationCall, String, Long?) -> Map<String, Any> =
        { call, traceId, duration ->
            val statusValue = call.response.status()?.value
            mapOf(
                "method" to call.request.httpMethod.value,
                "path" to call.request.uri,
                "status" to (statusValue ?: 0),
                "duration" to (duration ?: 0L),
                "traceId" to traceId
            )
        }

    /**
     *  Extracts a trace ID from the incoming call.
     *  By default resolves the W3C "traceparent" header first, then the
     *  legacy "X-Trace-ID" header (spec 005 §2).
     *
     *  @param call The incoming application call from which to extract the trace ID
     *  @return The extracted trace ID, or null to generate a new trace ID
     */
    var extractTraceIdFromCall: (ApplicationCall) -> String? = { call ->
        TraceContext.parseTraceparent(call.request.headers[TraceContext.TRACEPARENT_HEADER])?.traceId
            ?: call.request.headers[TraceContext.LEGACY_TRACE_HEADER]
    }

    // Whether to use the default interceptor to propagate trace IDs in call context
    var useDefaultInterceptor: Boolean = true

    internal fun toClientOptions(): LogTideClientOptions {
        if (!::clientOptions.isInitialized) throw IllegalStateException("Client options have not been provided. Call logtideClientOptions in the plugin configuration block to set them up.")
        return this.clientOptions.copy()
    }
}

val LogTidePlugin = createApplicationPlugin(
    name = "LogTide",
    createConfiguration = ::LogTidePluginConfig
) {
    val config = pluginConfig

    // Log plugin installation
    application.log.info("LogTide Plugin Initialized")
    application.log.info("  Service Name: ${config.serviceName}")
    application.log.info("  API URL: ${config.clientOptions.apiUrl}")
    application.log.info("  Batch Size: ${config.clientOptions.batchSize}")
    application.log.info("  Flush Interval: ${config.clientOptions.flushInterval}")
    application.log.info("  Log Requests: ${config.logRequests}")
    application.log.info("  Log Responses: ${config.logResponses}")
    application.log.info("  Log Errors: ${config.logErrors}")
    application.log.info("  Skip Health Check: ${config.skipHealthCheck}")
    if (config.skipPaths.isNotEmpty()) {
        application.log.info("  Skip Paths: ${config.skipPaths.joinToString(", ")}")
    }

    val client = LogTideClient(config.toClientOptions())
    application.log.info("  LogTide client created and ready")
    application.log.info("  Access client manually via: call.application.attributes[LogTideClientKey]")

    // Store client in application attributes for manual access
    application.attributes.put(LogTideClientKey, client)

    onCall { call ->
        val startTime = System.currentTimeMillis()
        val path = call.request.uri

        // Skip health checks and specified paths
        if (shouldSkip(path, config)) {
            return@onCall
        }

        // Per-request scope isolation (spec 004 §6): breadcrumbs/user/tags
        // set inside the handler stay local to this request.
        val scope = ScopeContext.current().clone()

        // Active span, new SERVER span (preset configured), or the inbound
        // trace id (always one, for coroutine propagation)
        val trace = RequestTracing.begin(
            call.request.httpMethod.value,
            call.request.path(),
            scope,
            { call.request.headers[it] },
            legacyTraceId = { config.extractTraceIdFromCall(call) ?: TraceContext.generateTraceId() },
        )
        val traceId = trace.traceId

        // Store trace ID for coroutine propagation
        call.attributes.put(TraceIdAttributeKey, traceId)
        call.attributes.put(RequestTraceKey, trace)
        call.attributes.put(RequestScopeKey, scope)
        call.attributes.put(RequestFinishedKey, AtomicBoolean(false))

        // Set ThreadLocal for backwards compatibility with non-suspend code
        client.setTraceId(traceId)

        // Log request
        if (config.logRequests) {
            trace.withSpan {
                client.info(
                    config.serviceName,
                    "Request received",
                    config.extractMetadataFromIncomingCall(call, traceId)
                )
            }
        }

        // Store start time for response logging
        call.attributes.put(StartTimeKey, startTime)
    }

    // The route is only known once routing has matched the call
    application.environment.monitor.subscribe(Routing.RoutingCallStarted) { routingCall ->
        routingCall.attributes.getOrNull(RequestTraceKey)?.setRoute(routeTemplate(routingCall.route))
    }

    // Intercept the call pipeline to propagate the trace in coroutine context
    // and to end the server span. The trace ID and scope elements make sure all
    // coroutines in the request handler have access to them.
    application.intercept(ApplicationCallPipeline.Call) {
        val trace = call.attributes.getOrNull(RequestTraceKey)
        val traceId = call.attributes.getOrNull(TraceIdAttributeKey)
        val scope = call.attributes.getOrNull(RequestScopeKey)

        var context: kotlin.coroutines.CoroutineContext = kotlin.coroutines.EmptyCoroutineContext
        if (config.useDefaultInterceptor) {
            if (scope != null) context += ScopeContext.asContextElement(scope)
            if (traceId != null) context += TraceIdElement(traceId)
        }
        trace?.span?.let { context += it.coroutineContext() }

        // The context elements are thread bound (the span, the scope). Switching to a
        // forwarding dispatcher makes withContext take the standard dispatched path,
        // which restores them on every thread; an unchanged dispatcher runs the block
        // undispatched, where Ktor's own resumption skips the restore and leaves the
        // span current on a pooled thread.
        val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as? CoroutineDispatcher
        if (dispatcher != null && context !== kotlin.coroutines.EmptyCoroutineContext) {
            context += ForwardingDispatcher(dispatcher)
        }

        try {
            withContext(context) {
                proceed()
            }
        } catch (e: CancellationException) {
            // client went away: not an error, the span ends now
            call.attributes.put(RequestFinishedKey, AtomicBoolean(true))
            trace?.end()
            throw e
        } catch (e: Throwable) {
            // StatusPages or the engine still answers; the status is known once
            // that answer is sent, which is when the span ends
            call.attributes.put(RequestFailureKey, e)
            throw e
        }
    }

    // The span ends once the response is sent, with its final status
    on(ResponseSent) { call -> finishRequestTrace(call) }

    // Safety net: a call that completes normally ends its span here, with its final
    // status, even if no response event fired. An exception that gets this far is
    // not ended here: StatusPages or the engine still answers it, and the status
    // of that answer (ResponseSent above) decides whether the span is an error.
    application.intercept(ApplicationCallPipeline.Setup) {
        proceed()
        finishRequestTrace(call)
    }

    val responseHandled = AttributeKey<Boolean>("RespondHandled")

    onCallRespond { call, body ->
        if (body !is OutgoingContent) return@onCallRespond
        if (call.attributes.getOrNull(responseHandled) == true) return@onCallRespond
        call.attributes.put(responseHandled, true)

        val path = call.request.uri

        if (shouldSkip(path, config)) {
            return@onCallRespond
        }

        val startTime = call.attributes.getOrNull(StartTimeKey)
        val duration = startTime?.let { System.currentTimeMillis() - it }
        val traceId = call.attributes.getOrNull(TraceIdAttributeKey)

        // Log response
        if (config.logResponses) {
            val effectiveTraceId = traceId ?: run {
                call.application.log.warn("Trace ID missing in response logging for path: $path, defaulting to 'unknown'. This may indicate a misconfiguration in the pipeline, such as disabling the default interceptor without supplying a new one in substitution.")
                "unknown"
            }

            val metadata = config.extractMetadataFromOutgoingContent(call, effectiveTraceId, duration)
            val trace = call.attributes.getOrNull(RequestTraceKey)
            val log = {
                client.info(
                    config.serviceName,
                    "Response sent",
                    metadata
                )
            }
            if (trace != null) trace.withSpan(log) else log()
        }

        // Clear trace ID (ThreadLocal cleanup)
        client.setTraceId(null)
    }
}

private val StartTimeKey = AttributeKey<Long>("LogTideStartTime")

private fun shouldSkip(path: String, config: LogTidePluginConfig): Boolean {
    if (config.skipHealthCheck && path == "/health") {
        return true
    }
    return path in config.skipPaths
}
