package dev.logtide.sdk

import okhttp3.Interceptor
import okhttp3.Response

/**
 * OkHttp interceptor that propagates the W3C `traceparent` (and `tracestate`)
 * header on outbound requests to downstream services:
 *
 * ```kotlin
 * val httpClient = OkHttpClient.Builder()
 *     .addInterceptor(TraceparentInterceptor())
 *     .build()
 * ```
 *
 * With the OpenTelemetry preset (`logtide-otel`) configured, each call gets a
 * CLIENT span (a child of the active span) and the header carries that span's
 * id with its real sampled flag. Without the preset the header comes from the
 * active span, then the current scope's trace context (a scope without a span
 * id gets a fresh one). Requests with no trace context, or with a
 * `traceparent` header already set, pass through untouched.
 */
class TraceparentInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header(TraceContext.TRACEPARENT_HEADER) != null) {
            return chain.proceed(request)
        }

        startClientSpan(request)?.let { span ->
            val builder = request.newBuilder()
                .header(TraceContext.TRACEPARENT_HEADER, span.traceparent)
            span.traceState?.let { builder.header(TRACESTATE_HEADER, it) }
            val response = try {
                chain.proceed(builder.build())
            } catch (e: Exception) {
                runCatching { span.recordException(e) }
                runCatching { span.end() }
                throw e
            }
            runCatching { span.setStatusCode(response.code) }
            runCatching { span.end() }
            return response
        }

        var traceId: String?
        var spanId: String?
        var sampled = true
        var traceState: String? = null
        val active = ActiveTraceContext.details()
        if (active != null) {
            traceId = active.traceId
            spanId = active.spanId
            sampled = active.sampled
            traceState = active.traceState
        } else {
            val scope = ScopeContext.threadLocalScope.get()
                ?: return chain.proceed(request)
            val (scopeTraceId, scopeSpanId) = scope.traceContext()
            traceId = scopeTraceId
            spanId = scopeSpanId
            sampled = scope.traceSampled() ?: true
            traceState = scope.traceState()
        }

        if (traceId == null) {
            return chain.proceed(request)
        }
        if (spanId == null) {
            // traceparent requires a parent id; mint one for this hop
            spanId = TraceContext.generateSpanId()
        }

        val builder = request.newBuilder()
            .header(
                TraceContext.TRACEPARENT_HEADER,
                TraceContext.formatTraceparent(traceId, spanId, sampled),
            )
        if (!traceState.isNullOrBlank() && request.header(TRACESTATE_HEADER) == null) {
            builder.header(TRACESTATE_HEADER, traceState)
        }
        return chain.proceed(builder.build())
    }

    /**
     * A CLIENT span when the preset is configured and the call belongs to a
     * trace: an active span exists, or no scope trace context does.
     */
    private fun startClientSpan(request: okhttp3.Request): ClientSpan? {
        val starter = ActiveTraceContext.clientSpanStarter ?: return null
        if (ActiveTraceContext.details() == null) {
            val scopeTrace = ScopeContext.threadLocalScope.get()?.traceContext()?.first
            if (scopeTrace != null) return null
        }
        return try {
            starter(request.method, request.url.toString())
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val TRACESTATE_HEADER = "tracestate"
    }
}
