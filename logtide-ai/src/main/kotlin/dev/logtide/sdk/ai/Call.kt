@file:JvmName("LogTideAi")
@file:JvmMultifileClass

package dev.logtide.sdk.ai

import dev.logtide.sdk.otel.LogTideOpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.context.Context
import java.time.Instant

/** Telemetry must never break the caller. Nothing is logged: a message here could quote content. */
internal inline fun safe(block: () -> Unit) {
    try {
        block()
    } catch (e: VirtualMachineError) {
        throw e
    } catch (_: Throwable) {
    }
}

internal fun <T : Any> attempt(block: () -> T?): T? {
    safe { return block() }
    return null
}

private const val MAX_OPEN_CALLS = 1000

/**
 * Calls not yet ended. A call nobody ends (a stream never read) must not stay
 * here for ever: past the cap the oldest is dropped, unexported.
 */
private val openCalls = LinkedHashSet<Call>()

/** End every call still open, with what it received: the SDK or the process is closing. */
private fun endOpenCalls() {
    val calls = synchronized(openCalls) { openCalls.toList() }
    calls.forEach { safe { it.finisher() } }
}

private val watchShutdown by lazy { safe { LogTideOpenTelemetry.beforeShutdown { endOpenCalls() } } }

internal class Call(private val span: Span, val captureContent: Boolean) : AiCall {
    /** How to end this call with what is known of it. */
    @Volatile
    var finisher: () -> Unit = { end() }

    private var ended = false
    private var failed = false

    init {
        watchShutdown
        synchronized(openCalls) {
            if (openCalls.size >= MAX_OPEN_CALLS) {
                val oldest = openCalls.iterator()
                // never ending a span is what keeps it from being exported
                oldest.next()
                oldest.remove()
            }
            openCalls.add(this)
        }
    }

    private fun dropped(): Boolean = synchronized(openCalls) { this !in openCalls }

    fun set(name: String, value: String?) {
        if (!value.isNullOrEmpty()) span.setAttribute(name, value)
    }

    fun set(name: String, value: Long?) {
        if (value != null && value >= 0) span.setAttribute(name, value)
    }

    fun rename(name: String) {
        safe { span.updateName(name) }
    }

    @Synchronized
    override fun recordUsage(usage: AiUsage) = safe {
        set("gen_ai.usage.input_tokens", usage.inputTokens)
        set("gen_ai.usage.output_tokens", usage.outputTokens)
        set("gen_ai.usage.cache_read.input_tokens", usage.cacheReadInputTokens)
        set("gen_ai.usage.cache_write.input_tokens", usage.cacheWriteInputTokens)
    }

    @Synchronized
    override fun recordResponse(response: AiResponse) = safe {
        set("gen_ai.response.model", response.model)
        set("gen_ai.response.id", response.id)
        val reasons = response.finishReasons?.filter { it.isNotEmpty() }
        if (!reasons.isNullOrEmpty()) {
            span.setAttribute(AttributeKey.stringArrayKey("gen_ai.response.finish_reasons"), reasons)
        }
        if (captureContent) {
            safe { response.outputMessages?.takeIf { it.isNotEmpty() }?.let { set("gen_ai.output.messages", Content.messages(it)) } }
            safe { response.toolResult?.let { set("gen_ai.tool.call.result", Content.value(it, true)) } }
        }
    }

    override fun recordError(error: Throwable) = safe {
        fail(error.javaClass.simpleName.ifEmpty { "Error" }, error.message, error)
    }

    /** Mark the call failed. [message] and [error] are only recorded with content on. */
    @Synchronized
    fun fail(type: String, message: String? = null, error: Throwable? = null) = safe {
        if (ended || failed) return@safe
        failed = true
        span.setAttribute("error.type", type)
        val event = Attributes.builder().put("exception.type", type)
        var status = type
        if (captureContent) {
            message?.let {
                status = Content.text(it)
                event.put("exception.message", status)
            }
            error?.let { event.put("exception.stacktrace", Content.text(it.stackTraceToString())) }
        }
        span.addEvent("exception", event.build())
        span.setStatus(StatusCode.ERROR, status)
    }

    override fun end() = end(null)

    /** End the span [at] that moment, or now. */
    @Synchronized
    fun end(at: Instant?) = safe {
        if (ended || dropped()) return@safe
        ended = true
        synchronized(openCalls) { openCalls.remove(this) }
        if (at == null) span.end() else span.end(at)
    }
}

private object NoCall : AiCall {
    override fun recordUsage(usage: AiUsage) {}
    override fun recordResponse(response: AiResponse) {}
    override fun recordError(error: Throwable) {}
    override fun end() {}
}

/** True when the preset of `logtide-otel` is installed. */
internal fun sdkReady(): Boolean = attempt { LogTideOpenTelemetry.tracer() } != null

/** A call on an initialised SDK, or null. */
internal fun beginCall(info: AiCallInfo, captured: Captured): Call? = attempt {
    val tracer = LogTideOpenTelemetry.tracer() ?: return@attempt null
    val tool = info.operation == "execute_tool"
    val subject = if (tool) info.toolName else info.model
    val span = tracer.spanBuilder(if (subject.isNullOrEmpty()) info.operation else "${info.operation} $subject")
        .setSpanKind(if (tool) SpanKind.INTERNAL else SpanKind.CLIENT)
        .setParent(captured.parent ?: Context.root())
        .setAttribute("gen_ai.operation.name", info.operation)
        .startSpan()
    // embedding input is never recorded, not even through an error that quotes it
    val capture = info.captureContent && info.operation != "embeddings"
    val call = Call(span, capture)
    safe {
        call.set("gen_ai.provider.name", info.provider)
        call.set("gen_ai.request.model", info.model)
        call.set("gen_ai.tool.name", info.toolName)
        call.set("gen_ai.conversation.id", info.conversationId ?: captured.conversationId)
    }
    if (capture && span.isRecording) {
        safe { info.systemInstructions?.takeIf { it.isNotEmpty() }?.let { call.set("gen_ai.system_instructions", Content.parts(it)) } }
        safe { info.inputMessages?.takeIf { it.isNotEmpty() }?.let { call.set("gen_ai.input.messages", Content.messages(it)) } }
        safe { info.toolArguments?.let { call.set("gen_ai.tool.call.arguments", Content.value(it, false)) } }
    }
    call
}

/**
 * Record a model call made without a wrapped client. Without an initialised SDK
 * the handle does nothing.
 */
fun startAiCall(info: AiCallInfo): AiCall = attempt<AiCall> { beginCall(info, Captured.now(info.scope)) } ?: NoCall
