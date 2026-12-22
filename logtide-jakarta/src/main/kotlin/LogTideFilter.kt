@file:Suppress("Unused")

package dev.logtide.sdk.jakarta

import dev.logtide.sdk.HttpFailures
import dev.logtide.sdk.LogTideClient
import dev.logtide.sdk.RequestTrace
import dev.logtide.sdk.RequestTracing
import dev.logtide.sdk.Scope
import dev.logtide.sdk.ScopeContext
import dev.logtide.sdk.withScope
import jakarta.servlet.*
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Jakarta Servlet Filter for automatic HTTP request/response logging
 *
 * Compatible with any Jakarta Servlet-based framework (Tomcat, Jetty, etc.)
 *
 * Async requests (`startAsync`) are one request: when the chain returns with
 * the async context started, the span, scope and trace id are detached from the
 * thread and an `AsyncListener` finishes the request (status, response log,
 * span end) exactly once, on completion, after recording an error or timeout.
 * Map the filter for `DispatcherType.ASYNC` too if you want logs written during
 * the async dispatch to carry the trace; it reuses the same span, never a new one.
 *
 * With the OpenTelemetry preset (`logtide-otel`) configured, each request gets
 * a SERVER span unless one is already active; request logs carry its trace and
 * span ids. The span is named `{METHOD}`, or `{METHOD} {pattern}` when Spring
 * MVC matched a handler.
 *
 * Example usage (web.xml):
 * ```xml
 * <filter>
 *     <filter-name>LogTideFilter</filter-name>
 *     <filter-class>dev.logtide.sdk.middleware.LogTideFilter</filter-class>
 * </filter>
 * ```
 *
 * Or programmatically:
 * ```kotlin
 * servletContext.addFilter("logTide", LogTideFilter(client, "my-service"))
 * ```
 */
class LogTideFilter(
    private val client: LogTideClient,
    private val serviceName: String,
    private val logRequests: Boolean = true,
    private val logResponses: Boolean = true,
    private val logErrors: Boolean = true,
    private val skipHealthCheck: Boolean = true,
    private val skipPaths: Set<String> = emptySet()
) : Filter {
    private val logger = LoggerFactory.getLogger(this::class.java)

    init {
        logger.info("LogTide Filter Initialized")
        logger.info("  Service Name: $serviceName")
        logger.info("  Log Requests: $logRequests")
        logger.info("  Log Responses: $logResponses")
        logger.info("  Log Errors: $logErrors")
        logger.info("  Skip Health Check: $skipHealthCheck")
        if (skipPaths.isNotEmpty()) {
            logger.info("  Skip Paths: ${skipPaths.joinToString(", ")}")
        }
        logger.info("  Jakarta Servlet filter ready for HTTP logging")
    }

    companion object {
        private const val START_TIME_ATTR = "logtide.startTime"
        private const val INFLIGHT_ATTR = "logtide.inflight"
        private const val SPRING_BEST_MATCHING_PATTERN =
            "org.springframework.web.servlet.HandlerMapping.bestMatchingPattern"
    }

    /** State of one request, kept as a request attribute across async dispatches. */
    private class Inflight(val trace: RequestTrace, val scope: Scope, val startTime: Long) {
        val finished = AtomicBoolean(false)

        /** Whether the scope and span are bound to the thread running the filter. */
        @Volatile
        var bound = true

        /** An error or timeout reported by the container for the async cycle. */
        @Volatile
        var error: Throwable? = null
    }

    override fun init(filterConfig: FilterConfig?) {
        // No initialization needed
    }

    override fun doFilter(
        request: ServletRequest,
        response: ServletResponse,
        chain: FilterChain
    ) {
        if (request !is HttpServletRequest || response !is HttpServletResponse) {
            chain.doFilter(request, response)
            return
        }

        val path = request.requestURI

        // Skip health checks and specified paths. Error dispatches belong to the
        // request that failed, which is already traced.
        if (shouldSkip(path) || request.dispatcherType == DispatcherType.ERROR) {
            chain.doFilter(request, response)
            return
        }

        // Async redispatch of a request we already started: same span and scope.
        if (request.dispatcherType == DispatcherType.ASYNC) {
            (request.getAttribute(INFLIGHT_ATTR) as? Inflight)?.let {
                resume(it, request, response, chain)
                return
            }
        }

        // Per-request scope isolation: breadcrumbs/user/tags set inside the
        // request stay local to it. The trace comes from the active span, a new
        // SERVER span (preset configured) or the inbound traceparent -> legacy
        // X-Trace-ID -> generated.
        withScope { scope ->
            val trace = RequestTracing.begin(
                request.method,
                path,
                scope,
                { request.getHeader(it) },
            )
            client.setTraceId(trace.traceId)
            trace.activate()

            val startTime = System.currentTimeMillis()
            request.setAttribute(START_TIME_ATTR, startTime)
            val inflight = Inflight(trace, scope, startTime)
            request.setAttribute(INFLIGHT_ATTR, inflight)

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

            var exception: Throwable? = null
            try {
                // Continue filter chain
                chain.doFilter(request, response)
            } catch (e: Throwable) {
                exception = e
                throw e
            } finally {
                if (exception == null && request.isAsyncStarted) {
                    // The request goes on from another thread: leave nothing bound
                    // here, and finish it when the async cycle completes.
                    detach(inflight)
                    listen(inflight, request, response)
                } else {
                    finish(request, response, exception, inflight)
                    client.setTraceId(null)
                }
            }
        }
    }

    /** The container redispatches an async request through the filter. */
    private fun resume(
        inflight: Inflight,
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val outer = ScopeContext.activate(inflight.scope)
        client.setTraceId(inflight.trace.traceId)
        inflight.trace.activate()
        inflight.bound = true
        try {
            chain.doFilter(request, response)
        } catch (e: Throwable) {
            inflight.error = e
            throw e
        } finally {
            inflight.trace.deactivate()
            inflight.bound = false
            client.setTraceId(null)
            ScopeContext.restore(outer)
            // The earlier listener finishes the request on completion; a new async
            // cycle needs its own listener
            if (request.isAsyncStarted) listen(inflight, request, response)
        }
    }

    /** Unbind the span (not the scope: [withScope] restores it) from this thread. */
    private fun detach(inflight: Inflight) {
        inflight.trace.deactivate()
        client.setTraceId(null)
        inflight.bound = false
    }

    private fun listen(inflight: Inflight, request: HttpServletRequest, response: HttpServletResponse) {
        try {
            request.asyncContext.addListener(object : AsyncListener {
                override fun onComplete(event: AsyncEvent) {
                    val res = event.suppliedResponse as? HttpServletResponse ?: response
                    finish(request, res, inflight.error, inflight)
                }

                // The container completes the request after these, which reaches
                // onComplete with the final status
                override fun onTimeout(event: AsyncEvent) {
                    inflight.error = event.throwable ?: TimeoutException("async request timed out")
                }

                override fun onError(event: AsyncEvent) {
                    event.throwable?.let { inflight.error = it }
                }

                override fun onStartAsync(event: AsyncEvent) {}
            })
        } catch (_: IllegalStateException) {
            // already completed
            finish(request, response, inflight.error, inflight)
        }
    }

    /** Route, status, response log and span end, exactly once per request, on any thread. */
    private fun finish(
        request: HttpServletRequest,
        response: HttpServletResponse,
        exception: Throwable?,
        inflight: Inflight,
    ) {
        if (!inflight.finished.compareAndSet(false, true)) return
        val trace = inflight.trace
        val path = request.requestURI

        trace.setRoute(
            (request.getAttribute(SPRING_BEST_MATCHING_PATTERN) as? String)
                ?.takeIf { it.isNotBlank() && it != "/**" }
        )
        // The final status decides whether the span is an error; an escaped
        // exception gets its status from the container (still 200 here)
        trace.complete(response.status, exception, escaped = exception != null)
        val status = HttpFailures.finalStatus(response.status, exception, escaped = true) ?: response.status
        val duration = System.currentTimeMillis() - inflight.startTime

        // bound to the request thread already, or bind just for the log call
        val outer = if (inflight.bound) null else ScopeContext.activate(inflight.scope)
        try {
            trace.withSpan {
                // Log error if exception occurred
                if (exception != null && logErrors) {
                    client.error(
                        serviceName,
                        "Request failed",
                        mapOf(
                            "method" to request.method,
                            "path" to path,
                            "status" to status,
                            "duration" to (duration ?: 0L),
                            "error" to listOfNotNull(
                                exception::class.simpleName?.let { "name" to it },
                                exception.message?.let { "message" to it },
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
                            "duration" to (duration ?: 0L)
                        )
                    )
                }
            }
        } finally {
            if (!inflight.bound) ScopeContext.restore(outer)
        }

        // Clear trace ID context and end the server span
        trace.end()
    }

    override fun destroy() {
        // No cleanup needed
    }

    private fun shouldSkip(path: String): Boolean {
        if (skipHealthCheck && (path == "/health" || path == "/actuator/health")) {
            return true
        }
        return path in skipPaths
    }
}