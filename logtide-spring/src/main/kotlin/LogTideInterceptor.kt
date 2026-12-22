@file:Suppress("Unused")

package dev.logtide.sdk.spring

import dev.logtide.sdk.HttpFailures
import dev.logtide.sdk.LogTideClient
import dev.logtide.sdk.RequestTrace
import dev.logtide.sdk.RequestTracing
import dev.logtide.sdk.Scope
import dev.logtide.sdk.ScopeContext
import jakarta.servlet.AsyncEvent
import jakarta.servlet.AsyncListener
import jakarta.servlet.DispatcherType
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.web.servlet.DispatcherServlet
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.servlet.AsyncHandlerInterceptor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Spring Boot HandlerInterceptor for automatic HTTP request/response logging
 *
 * With the OpenTelemetry preset (`logtide-otel`) configured, each request gets
 * a SERVER span named `{METHOD} {route pattern}` (just `{METHOD}` when no
 * handler matched) unless a span is already active, and request logs carry its
 * trace and span ids.
 *
 * Async requests (suspend controllers, `Callable`, `DeferredResult`,
 * `WebAsyncTask`) are one request: the span and scope are detached from the
 * first thread when concurrent handling starts, re-attached on the async
 * dispatch (no second span, no second "Request started" log) and ended once,
 * in `afterCompletion`. An `AsyncListener` ends it if no dispatch follows.
 *
 * Example usage:
 * ```kotlin
 * @Configuration
 * class WebConfig : WebMvcConfigurer {
 *     @Bean
 *     fun logTideClient() = LogTideClient(...)
 *
 *     override fun addInterceptors(registry: InterceptorRegistry) {
 *         registry.addInterceptor(LogTideInterceptor(logTideClient(), "my-service"))
 *     }
 * }
 * ```
 */
class LogTideInterceptor(
    private val client: LogTideClient,
    private val serviceName: String,
    private val logRequests: Boolean = true,
    private val logResponses: Boolean = true,
    private val logErrors: Boolean = true,
    private val skipHealthCheck: Boolean = true,
    private val skipPaths: Set<String> = emptySet()
) : AsyncHandlerInterceptor {
    private val logger = LoggerFactory.getLogger(this::class.java)

    init {
        logger.info("LogTide Interceptor Initialized")
        logger.info("  Service Name: $serviceName")
        logger.info("  Log Requests: $logRequests")
        logger.info("  Log Responses: $logResponses")
        logger.info("  Log Errors: $logErrors")
        logger.info("  Skip Health Check: $skipHealthCheck")
        if (skipPaths.isNotEmpty()) {
            logger.info("  Skip Paths: ${skipPaths.joinToString(", ")}")
        }
        logger.info("  Spring Boot interceptor ready for HTTP logging")
    }

    companion object {
        private const val START_TIME_ATTR = "logtide.startTime"
        private const val INFLIGHT_ATTR = "logtide.inflight"
    }

    /** State of one request, kept as a request attribute across async dispatches. */
    private class Inflight(
        val trace: RequestTrace,
        val scope: Scope,
    ) {
        val finished = AtomicBoolean(false)

        /** Scope that was current on the thread before this request activated its own. */
        var previous: Scope? = null

        /** Whether the trace, scope and trace id are currently bound to a thread. */
        @Volatile
        var bound = false
    }

    override fun preHandle(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: Any
    ): Boolean {
        val path = request.requestURI

        // Skip health checks and specified paths. Error dispatches (/error)
        // belong to the request that failed, which is already traced.
        if (shouldSkip(path) || request.dispatcherType == DispatcherType.ERROR) {
            return true
        }

        // Async dispatch of a request we already started: same trace and scope,
        // no second span and no second "Request started" log.
        if (request.dispatcherType == DispatcherType.ASYNC) {
            (request.getAttribute(INFLIGHT_ATTR) as? Inflight)?.let {
                attach(it)
                return true
            }
        }

        // Per-request scope isolation: push a clone, restored in afterCompletion.
        // The trace comes from the active span, a new SERVER span (preset
        // configured) or the inbound traceparent -> legacy X-Trace-ID -> generated.
        val scope = ScopeContext.current().clone()
        val trace = RequestTracing.begin(
            request.method,
            path,
            scope,
            { request.getHeader(it) },
        )
        val inflight = Inflight(trace, scope)
        request.setAttribute(INFLIGHT_ATTR, inflight)
        attach(inflight)
        trace.setRoute(routeOf(request))

        // Store start time
        request.setAttribute(START_TIME_ATTR, System.currentTimeMillis())

        // Log request
        if (logRequests) {
            client.info(
                serviceName,
                "Request started",
                mapOf(
                    "method" to request.method,
                    "path" to path,
                    "query" to (request.queryString ?: ""),
                    "remoteAddr" to request.remoteAddr
                )
            )
        }

        return true
    }

    /** Bind the request's trace, scope and trace id to the current thread. */
    private fun attach(inflight: Inflight) {
        client.setTraceId(inflight.trace.traceId)
        inflight.previous = ScopeContext.activate(inflight.scope)
        inflight.trace.activate()
        inflight.bound = true
    }

    /** Unbind everything thread-bound without ending the span. */
    private fun detach(inflight: Inflight) {
        if (!inflight.bound) return
        inflight.bound = false
        inflight.trace.deactivate()
        client.setTraceId(null)
        ScopeContext.restore(inflight.previous)
        inflight.previous = null
    }

    /** The handler returned but the request continues on another thread. */
    override fun afterConcurrentHandlingStarted(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: Any
    ) {
        val inflight = request.getAttribute(INFLIGHT_ATTR) as? Inflight ?: return
        detach(inflight)
        if (request.isAsyncStarted) {
            try {
                request.asyncContext.addListener(object : AsyncListener {
                    // Spring turns a timeout or an error into an async dispatch, so
                    // afterCompletion normally ends the request. onComplete is the
                    // safety net when no dispatch happens (for example the client
                    // went away): it finishes the request exactly once.
                    override fun onComplete(event: AsyncEvent) {
                        val res = event.suppliedResponse as? HttpServletResponse ?: response
                        finish(request, res, null, inflight)
                    }

                    override fun onTimeout(event: AsyncEvent) {}

                    override fun onError(event: AsyncEvent) {
                        if (!inflight.finished.get()) event.throwable?.let { inflight.trace.recordException(it) }
                    }

                    // a new async cycle registers its own listener
                    override fun onStartAsync(event: AsyncEvent) {}
                })
            } catch (_: IllegalStateException) {
                // async context already completed: afterCompletion will finish
            }
        }
    }

    override fun afterCompletion(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: Any,
        ex: Exception?
    ) {
        val path = request.requestURI

        if (shouldSkip(path) || request.dispatcherType == DispatcherType.ERROR) {
            return
        }

        val inflight = request.getAttribute(INFLIGHT_ATTR) as? Inflight
        finish(request, response, ex, inflight)
        inflight?.let { detach(it) }
        client.setTraceId(null)
    }

    /** Status, response log and span end, exactly once per request, on any thread. */
    private fun finish(
        request: HttpServletRequest,
        response: HttpServletResponse,
        ex: Exception?,
        inflight: Inflight?,
    ) {
        if (inflight != null && !inflight.finished.compareAndSet(false, true)) return
        val trace = inflight?.trace
        val path = request.requestURI

        // The final status decides whether the span is an error. An exception that
        // escaped gets its status from the container (response.status may still be
        // 200), one an exception resolver handled already has it on the response.
        val resolved = request.getAttribute(DispatcherServlet.EXCEPTION_ATTRIBUTE) as? Throwable
        trace?.complete(response.status, ex ?: resolved, escaped = ex != null)
        val status = HttpFailures.finalStatus(response.status, ex, escaped = true) ?: response.status

        val startTime = request.getAttribute(START_TIME_ATTR) as? Long
        val duration = startTime?.let { System.currentTimeMillis() - it }

        // The scope and span are bound already on the request thread; on any other
        // thread (async listener) bind them just for the log call.
        val rebind = inflight != null && !inflight.bound
        val outer = if (rebind) ScopeContext.activate(inflight!!.scope) else null
        try {
            inSpan(trace) {
                // Log error if exception occurred
                if (ex != null && logErrors) {
                    client.error(
                        serviceName,
                        "Request failed",
                        mapOf(
                            "method" to request.method,
                            "path" to path,
                            "status" to response.status,
                            "duration" to (duration ?: 0L),
                            "error" to listOfNotNull(
                                ex::class.simpleName?.let { "name" to it },
                                ex.message?.let { "message" to it },
                            ).toMap()
                        )
                    )
                } else if (logResponses) {
                    // Log successful response
                    client.info(
                        serviceName,
                        "Request completed",
                        mapOf(
                            "method" to request.method,
                            "path" to path,
                            "status" to response.status,
                            "duration" to (duration ?: 0L) as Any
                        )
                    )
                }
            }
        } finally {
            if (rebind) ScopeContext.restore(outer)
        }

        trace?.end()
    }

    private fun inSpan(trace: RequestTrace?, block: () -> Unit) {
        if (trace != null) trace.withSpan(block) else block()
    }

    /** Matched handler pattern, e.g. `/users/{id}`; null when none (or the catch-all). */
    private fun routeOf(request: HttpServletRequest): String? {
        val pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) as? String
        return pattern?.takeIf { it.isNotBlank() && it != "/**" }
    }

    private fun shouldSkip(path: String): Boolean {
        if (skipHealthCheck && (path == "/health" || path == "/actuator/health")) {
            return true
        }
        return path in skipPaths
    }
}