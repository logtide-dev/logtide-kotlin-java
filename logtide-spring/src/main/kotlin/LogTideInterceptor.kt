@file:Suppress("Unused")

package dev.logtide.sdk.spring

import dev.logtide.sdk.LogTideClient
import dev.logtide.sdk.RequestTrace
import dev.logtide.sdk.RequestTracing
import dev.logtide.sdk.Scope
import dev.logtide.sdk.ScopeContext
import jakarta.servlet.DispatcherType
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.web.servlet.DispatcherServlet
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.HandlerMapping

/**
 * Spring Boot HandlerInterceptor for automatic HTTP request/response logging
 *
 * With the OpenTelemetry preset (`logtide-otel`) configured, each request gets
 * a SERVER span named `{METHOD} {route pattern}` (just `{METHOD}` when no
 * handler matched) unless a span is already active, and request logs carry its
 * trace and span ids.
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
) : HandlerInterceptor {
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
        private const val PREVIOUS_SCOPE_ATTR = "logtide.previousScope"
        private const val TRACE_ATTR = "logtide.trace"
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
        client.setTraceId(trace.traceId)
        val previous = ScopeContext.activate(scope)
        request.setAttribute(PREVIOUS_SCOPE_ATTR, PreviousScope(previous))
        request.setAttribute(TRACE_ATTR, trace)
        trace.activate()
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

        val trace = request.getAttribute(TRACE_ATTR) as? RequestTrace
        // An exception that escaped, or one an exception resolver turned into a 5xx
        val failure = ex
            ?: (request.getAttribute(DispatcherServlet.EXCEPTION_ATTRIBUTE) as? Throwable)
                ?.takeIf { response.status >= 500 }
        if (failure != null) trace?.recordException(failure)
        trace?.setStatusCode(response.status)

        val startTime = request.getAttribute(START_TIME_ATTR) as? Long
        val duration = startTime?.let { System.currentTimeMillis() - it }

        // Log error if exception occurred
        if (ex != null && logErrors) {
            client.error(
                serviceName,
                "Request failed",
                mapOf(
                    "method" to request.method,
                    "path" to path,
                    "status" to response.status,
                    "duration" to (duration ?: 0L) as Any,
                    "error" to mapOf(
                        "name" to ex::class.simpleName,
                        "message" to ex.message
                    )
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

        // End the server span, clear trace ID context and restore the outer scope
        trace?.end()
        request.removeAttribute(TRACE_ATTR)
        client.setTraceId(null)
        (request.getAttribute(PREVIOUS_SCOPE_ATTR) as? PreviousScope)?.let {
            ScopeContext.restore(it.scope)
            request.removeAttribute(PREVIOUS_SCOPE_ATTR)
        }
    }

    /** Wrapper so a null previous scope can travel through request attributes. */
    private class PreviousScope(val scope: Scope?)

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