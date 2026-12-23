package dev.logtide.sdk.ai

import dev.logtide.sdk.Scope
import dev.logtide.sdk.ScopeContext
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.context.Context

/** What a call takes from where the application made it. */
internal class Captured(private val conversation: Conversation?, val parent: Context?) {

    val conversationId: String? get() = conversation?.id

    val isEmpty: Boolean get() = conversation == null && parent == null

    /** What of this is still going on: an open conversation, a span that has not ended. */
    fun stillOpen() = Captured(
        conversation?.takeIf { it.open },
        parent?.takeIf { Span.fromContext(it).isRecording },
    )

    fun withConversationId(id: String?) = Captured(id?.let(::Conversation), parent)

    companion object {

        val EMPTY = Captured(null, null)

        /** The given scope, else the active span, else the current scope's span, else nothing. */
        fun now(scope: Scope? = null): Captured {
            val parent = scope?.let(::remote)
                ?: Context.current().takeIf { Span.fromContext(it).spanContext.isValid }
                ?: ScopeContext.currentOrNull()?.let(::remote)
            return Captured(dev.logtide.sdk.ai.conversation.get(), parent)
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
