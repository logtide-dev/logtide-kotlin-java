package dev.logtide.sdk.otel

import dev.logtide.sdk.ClientSpan
import dev.logtide.sdk.ServerSpan
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.Context
import io.opentelemetry.context.propagation.TextMapGetter
import io.opentelemetry.context.propagation.TextMapSetter
import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class OtelServerSpan private constructor(
    private val span: Span,
    private val context: Context,
    private val method: String,
) : ServerSpan {

    override val traceId: String = span.spanContext.traceId
    override val spanId: String = span.spanContext.spanId

    @Volatile
    private var lastError: Throwable? = null

    override fun setRoute(route: String?) {
        if (route.isNullOrBlank()) return
        span.updateName("$method $route")
        span.setAttribute("http.route", route)
    }

    override fun setStatusCode(code: Int) {
        span.setAttribute("http.status_code", code.toLong())
        // The status decides: 5xx is an error (with the recorded error's message
        // when there is one), anything below keeps the span unset
        if (code >= 500) {
            val error = lastError
            span.setStatus(StatusCode.ERROR, error?.let { it.message ?: it.javaClass.simpleName } ?: "HTTP $code")
        }
    }

    override fun recordException(error: Throwable) {
        span.recordException(error)
        lastError = error
    }

    override fun activate(): AutoCloseable = context.makeCurrent()

    override fun coroutineContext(): CoroutineContext = ContextElement(context)

    override fun end() {
        span.end()
    }

    companion object {
        private val getter = object : TextMapGetter<(String) -> String?> {
            override fun keys(carrier: (String) -> String?): Iterable<String> = emptyList()
            override fun get(carrier: ((String) -> String?)?, key: String): String? = carrier?.invoke(key)
        }

        fun start(
            tracer: Tracer,
            method: String,
            path: String,
            header: (String) -> String?,
        ): OtelServerSpan {
            val name = method.ifBlank { "HTTP" }
            val parent = W3CTraceContextPropagator.getInstance().extract(Context.root(), header, getter)
            val span = tracer.spanBuilder(name)
                .setSpanKind(SpanKind.SERVER)
                .setParent(parent)
                .setAttribute("http.method", name)
                .setAttribute("http.target", path)
                .startSpan()
            return OtelServerSpan(span, parent.with(span), name)
        }
    }
}

/** Makes an OpenTelemetry [Context] current wherever the coroutine runs. */
internal class ContextElement(private val otelContext: Context) :
    AbstractCoroutineContextElement(Key), ThreadContextElement<io.opentelemetry.context.Scope> {

    companion object Key : CoroutineContext.Key<ContextElement>

    override fun updateThreadContext(context: CoroutineContext): io.opentelemetry.context.Scope =
        otelContext.makeCurrent()

    override fun restoreThreadContext(context: CoroutineContext, oldState: io.opentelemetry.context.Scope) {
        oldState.close()
    }
}

internal class OtelClientSpan private constructor(
    private val span: Span,
    override val traceparent: String,
    override val traceState: String?,
) : ClientSpan {

    @Volatile
    private var hasError = false

    override fun setStatusCode(code: Int) {
        span.setAttribute("http.status_code", code.toLong())
        if (code >= 500 && !hasError) span.setStatus(StatusCode.ERROR, "HTTP $code")
    }

    override fun recordException(error: Throwable) {
        span.recordException(error)
        span.setStatus(StatusCode.ERROR, error.message ?: error.javaClass.simpleName)
        hasError = true
    }

    override fun end() {
        span.end()
    }

    companion object {
        private val setter = TextMapSetter<MutableMap<String, String>> { carrier, key, value ->
            carrier?.put(key, value)
        }

        /** Scheme, host and path only: no credentials, query or fragment. */
        internal fun safeUrl(url: String): String =
            url.substringBefore('#').substringBefore('?').replace(Regex("^([a-z][a-z0-9+.-]*://)[^/@]*@"), "$1")

        fun start(tracer: Tracer, method: String, url: String): OtelClientSpan {
            val name = method.ifBlank { "HTTP" }
            val span = tracer.spanBuilder(name)
                .setSpanKind(SpanKind.CLIENT)
                .setAttribute("http.method", name)
                .setAttribute("http.url", safeUrl(url))
                .startSpan()
            val carrier = mutableMapOf<String, String>()
            W3CTraceContextPropagator.getInstance().inject(Context.current().with(span), carrier, setter)
            return OtelClientSpan(span, carrier.getValue("traceparent"), carrier["tracestate"])
        }
    }
}
