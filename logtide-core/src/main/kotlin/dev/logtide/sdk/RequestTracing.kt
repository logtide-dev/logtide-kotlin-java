package dev.logtide.sdk

/**
 * Trace handling of one inbound HTTP request, shared by the Spring, Ktor and
 * Jakarta integrations.
 *
 * With an active span (an OpenTelemetry agent or instrumentation library) the
 * request uses it. When the OpenTelemetry preset is configured and no span is
 * active, a SERVER span is started. Without OpenTelemetry the trace id comes
 * from the inbound `traceparent`, then the legacy `X-Trace-ID` header, then
 * is generated, and no span exists.
 */
class RequestTrace internal constructor(
    /** Trace id of the request. */
    val traceId: String,
    /** Span id of the request, when there is a span. */
    val spanId: String?,
    val span: ServerSpan?,
) {
    private var activation: AutoCloseable? = null
    private var ended = false

    /** Make the server span current on this thread (until [end]). No-op without a span. */
    fun activate(): RequestTrace {
        if (span != null && activation == null) activation = safe { span.activate() }
        return this
    }

    /**
     * Undo [activate] on this thread without ending the span, so a request
     * that continues on another thread (async servlet) does not leave its span
     * current on a pooled thread. Call it on the thread that activated.
     */
    fun deactivate() {
        safe { activation?.close() }
        activation = null
    }

    /** Run [block] with the server span current on this thread. */
    fun <T> withSpan(block: () -> T): T {
        val handle = if (span != null && activation == null) safe { span.activate() } else null
        try {
            return block()
        } finally {
            safe { handle?.close() }
        }
    }

    fun setRoute(route: String?) {
        safe { span?.setRoute(route) }
    }

    fun setStatusCode(code: Int) {
        safe { span?.setStatusCode(code) }
    }

    fun recordException(error: Throwable) {
        safe { span?.recordException(error) }
    }

    /** Restore the previous current span and end the server span. */
    fun end() {
        if (ended) return
        ended = true
        safe { activation?.close() }
        activation = null
        safe { span?.end() }
    }

    private inline fun <T> safe(block: () -> T): T? = try {
        block()
    } catch (_: Exception) {
        null
    }
}

object RequestTracing {

    /**
     * Resolve the request's trace and update [scope]'s trace context.
     *
     * @param header case-insensitive request header lookup
     * @param legacyTraceId id to use without OpenTelemetry instead of the
     *   inbound `traceparent` / `X-Trace-ID` / generated resolution
     */
    @JvmOverloads
    fun begin(
        method: String?,
        path: String?,
        scope: Scope,
        header: (String) -> String?,
        legacyTraceId: (() -> String?)? = null,
    ): RequestTrace {
        ActiveTraceContext.details()?.let { active ->
            scope.setTraceContext(active.traceId, active.spanId, active.sampled, active.traceState)
            return RequestTrace(active.traceId, active.spanId, null)
        }

        val starter = ActiveTraceContext.serverSpanStarter
        if (starter != null) {
            val span = try {
                starter(method.orEmpty().uppercase(), path.orEmpty(), header)
            } catch (_: Exception) {
                null
            }
            if (span != null) {
                scope.setTraceContext(span.traceId, span.spanId)
                return RequestTrace(span.traceId, span.spanId, span)
            }
        }

        val inbound = TraceContext.parseTraceparent(header(TraceContext.TRACEPARENT_HEADER))
        val traceId = legacyTraceId?.invoke()
            ?: TraceContext.resolveTraceId(
                header(TraceContext.TRACEPARENT_HEADER),
                header(TraceContext.LEGACY_TRACE_HEADER),
            )
        if (inbound != null && inbound.traceId == traceId) {
            scope.setTraceContext(
                traceId,
                null,
                inbound.sampled,
                header("tracestate")?.takeIf { it.isNotBlank() },
            )
        } else {
            scope.setTraceContext(traceId)
        }
        return RequestTrace(traceId, null, null)
    }
}
