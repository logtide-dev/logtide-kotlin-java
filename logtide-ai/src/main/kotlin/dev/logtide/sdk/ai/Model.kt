package dev.logtide.sdk.ai

import dev.logtide.sdk.Scope

/** Options of a wrapped client. */
data class AiOptions @JvmOverloads constructor(
    /** Record messages, system instructions and error messages. */
    val captureContent: Boolean = false,
    /** Conversation id of every call of the client; `withConversation` wins over it. */
    val conversationId: String? = null,
    /** Replaces `gen_ai.provider.name`, for compatible providers. */
    val provider: String? = null,
    /** Leave on the OpenTelemetry spans the client makes itself: its calls are then counted twice. */
    val keepClientTelemetry: Boolean = false,
)

/** One piece of a message, in the OpenTelemetry GenAI shape. */
data class AiPart @JvmOverloads constructor(
    val type: String,
    val fields: Map<String, Any?> = emptyMap(),
) {
    companion object {
        @JvmStatic
        fun text(content: String) = AiPart("text", mapOf("content" to content))

        @JvmStatic
        fun reasoning(content: String) = AiPart("reasoning", mapOf("content" to content))

        @JvmStatic
        fun toolCall(id: String?, name: String?, arguments: Any?) =
            AiPart("tool_call", mapOf("id" to id, "name" to name, "arguments" to arguments))

        @JvmStatic
        fun toolCallResponse(id: String?, response: Any?) =
            AiPart("tool_call_response", mapOf("id" to id, "response" to response))
    }
}

data class AiMessage @JvmOverloads constructor(
    val role: String,
    val parts: List<AiPart>,
    val finishReason: String? = null,
)

/** What is known when a manual call starts. Java: [AiCallInfo.builder]. */
data class AiCallInfo(
    /** `chat`, `text_completion`, `generate_content`, `embeddings` or `execute_tool`. */
    val operation: String = "chat",
    val provider: String? = null,
    val model: String? = null,
    /** Wins over `withConversation`. */
    val conversationId: String? = null,
    /** For `execute_tool`. */
    val toolName: String? = null,
    /** For `execute_tool`; only recorded with [captureContent]. */
    val toolArguments: Any? = null,
    val captureContent: Boolean = false,
    /** Only recorded with [captureContent]. */
    val inputMessages: List<AiMessage>? = null,
    /** Only recorded with [captureContent]. */
    val systemInstructions: List<AiPart>? = null,
    /** Make the call a child of this scope's span. */
    val scope: Scope? = null,
) {
    class Builder {
        private var info = AiCallInfo()
        fun operation(value: String) = apply { info = info.copy(operation = value) }
        fun provider(value: String?) = apply { info = info.copy(provider = value) }
        fun model(value: String?) = apply { info = info.copy(model = value) }
        fun conversationId(value: String?) = apply { info = info.copy(conversationId = value) }
        fun toolName(value: String?) = apply { info = info.copy(toolName = value) }
        fun toolArguments(value: Any?) = apply { info = info.copy(toolArguments = value) }
        fun captureContent(value: Boolean) = apply { info = info.copy(captureContent = value) }
        fun inputMessages(value: List<AiMessage>?) = apply { info = info.copy(inputMessages = value) }
        fun systemInstructions(value: List<AiPart>?) = apply { info = info.copy(systemInstructions = value) }
        fun scope(value: Scope?) = apply { info = info.copy(scope = value) }
        fun build(): AiCallInfo = info
    }

    companion object {
        @JvmStatic
        fun builder() = Builder()
    }
}

data class AiUsage @JvmOverloads constructor(
    /** All input tokens, cached ones included. */
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val cacheReadInputTokens: Long? = null,
    val cacheWriteInputTokens: Long? = null,
)

data class AiResponse @JvmOverloads constructor(
    val model: String? = null,
    val id: String? = null,
    val finishReasons: List<String>? = null,
    /** Only recorded with content on. */
    val outputMessages: List<AiMessage>? = null,
    /** What the tool of an `execute_tool` span answered; only recorded with content on. */
    val toolResult: Any? = null,
)

/** A call being recorded. [end] is idempotent; `close` is the same. */
interface AiCall : AutoCloseable {
    fun recordUsage(usage: AiUsage)
    fun recordResponse(response: AiResponse)
    fun recordError(error: Throwable)
    fun end()
    override fun close() = end()
}
