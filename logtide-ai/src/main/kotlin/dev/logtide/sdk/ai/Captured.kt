package dev.logtide.sdk.ai

import dev.logtide.sdk.Scope
import dev.logtide.sdk.ScopeContext
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.context.Context

/** What a call takes from where the application made it. */
internal class Captured(val conversationId: String?, val parent: Context?) {

    val isEmpty: Boolean get() = conversationId == null && parent == null

    /** What was captured wins; the rest comes from [later]. */
    fun or(later: Captured) = Captured(conversationId ?: later.conversationId, parent ?: later.parent)

    companion object {

        /** The given scope, else the active span, else the current scope's span, else nothing. */
        fun now(scope: Scope? = null): Captured {
            val parent = scope?.let(::remote)
                ?: Context.current().takeIf { Span.fromContext(it).spanContext.isValid }
                ?: ScopeContext.currentOrNull()?.let(::remote)
            return Captured(conversation.get(), parent)
        }

        private fun remote(scope: Scope): Context? {
            val (traceId, spanId) = scope.traceContext()
            if (traceId == null || spanId == null) return null
            val state = TraceState.builder()
            scope.traceState()?.split(',')?.asReversed()?.forEach {
                val at = it.indexOf('=')
                if (at > 0) state.put(it.substring(0, at).trim(), it.substring(at + 1).trim())
            }
            val flags = if (scope.traceSampled() == false) TraceFlags.getDefault() else TraceFlags.getSampled()
            val context = SpanContext.createFromRemoteParent(traceId, spanId, flags, state.build())
            return if (context.isValid) Context.root().with(Span.wrap(context)) else null
        }
    }
}
