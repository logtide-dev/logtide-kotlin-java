package dev.logtide.sdk.ai

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

private fun part(block: JsonObject): List<AiPart> = when (val type = block.text("type")) {
    "text" -> textPart(block.text("text"))
    "thinking" -> block.text("thinking")?.takeIf { it.isNotEmpty() }?.let { listOf(AiPart.reasoning(it)) }.orEmpty()
    "tool_use", "server_tool_use", "mcp_tool_use" ->
        listOf(AiPart.toolCall(block.text("id"), block.text("name"), arguments(block["input"])))
    "tool_result", "mcp_tool_result" -> {
        val content = block["content"]
        val response: Any? = if (content is JsonArray) content.filterIsInstance<JsonObject>().flatMap(::part) else content
        listOf(AiPart.toolCallResponse(block.text("tool_use_id"), response))
    }
    "image", "document" -> listOf(filePart(type, block))
    // redacted thinking, server tool results, ...: only their kind
    else -> otherPart(type)
}

private fun parts(content: JsonElement?): List<AiPart> =
    content.text?.let(::textPart) ?: (content as? JsonArray)?.filterIsInstance<JsonObject>()?.flatMap(::part).orEmpty()

private val USAGE_FIELDS =
    listOf("input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens")

/**
 * With `usage.iterations` (compaction, fallback, advisor) the top-level counts
 * cover only part of the request: the API defines the total as the sum of all.
 */
private fun totalUsage(usage: JsonObject): JsonObject {
    val entries = usage.objects("iterations")
    if (entries.isEmpty() || entries.any { it.long("input_tokens") == null || it.long("output_tokens") == null }) {
        return usage
    }
    return JsonObject(
        USAGE_FIELDS.mapNotNull { field ->
            val values = entries.mapNotNull { it.long(field) }
            if (values.isEmpty()) null else field to JsonPrimitive(values.sum())
        }.toMap()
    )
}

private fun messagesResponse(call: Call, data: JsonObject) {
    data.obj("usage")?.let { reported ->
        val usage = totalUsage(reported)
        val read = usage.long("cache_read_input_tokens")
        val written = usage.long("cache_creation_input_tokens")
        call.recordUsage(
            AiUsage(
                // Anthropic counts cached tokens apart from `input_tokens`
                inputTokens = usage.long("input_tokens")?.let { it + (read ?: 0) + (written ?: 0) },
                outputTokens = usage.long("output_tokens"),
                cacheReadInputTokens = read,
                cacheWriteInputTokens = written,
            )
        )
    }
    val stop = data.text("stop_reason")
    var output: List<AiMessage>? = null
    if (call.captureContent) {
        val out = parts(data["content"])
        if (out.isNotEmpty()) output = listOf(AiMessage("assistant", out, stop))
    }
    call.recordResponse(AiResponse(data.text("model"), data.text("id"), listOfNotNull(stop), output))
}

private class MessagesCollector(private val capture: Boolean) : Collector {
    private val data = mutableMapOf<String, JsonElement>()
    private val usage = mutableMapOf<String, JsonElement>()
    private val blocks = sortedMapOf<Long, JsonObject>()
    private val texts = sortedMapOf<Long, Growing>()
    private val thoughts = sortedMapOf<Long, Growing>()
    private val inputs = sortedMapOf<Long, Growing>()

    private fun usage(next: JsonObject?, skip: Set<String> = emptySet()) {
        next?.forEach { (key, value) -> if (value != JsonNull && key !in skip) usage[key] = value }
    }

    override fun add(event: JsonObject) {
        when (val type = event.text("type")) {
            "message_start" -> {
                val message = event.obj("message")
                message?.get("id")?.let { data["id"] = it }
                message?.get("model")?.let { data["model"] = it }
                // its `output_tokens` is a placeholder until a later event says otherwise
                usage(message.obj("usage"), setOf("output_tokens", "iterations"))
            }
            "message_delta" -> {
                event.obj("delta")?.get("stop_reason")?.takeUnless { it == JsonNull }?.let { data["stop_reason"] = it }
                usage(event.obj("usage"))
            }
            else -> if (capture) content(type, event)
        }
    }

    private fun content(type: String?, event: JsonObject) {
        val index = event.long("index") ?: return
        if (type == "content_block_start") {
            event.obj("content_block")?.let { blocks[index] = it }
        } else if (type == "content_block_delta") {
            val delta = event.obj("delta")
            when (delta.text("type")) {
                "text_delta" -> texts.getOrPut(index) { Growing() }.add(delta.text("text"))
                "thinking_delta" -> thoughts.getOrPut(index) { Growing() }.add(delta.text("thinking"))
                "input_json_delta" -> inputs.getOrPut(index) { Growing() }.add(delta.text("partial_json"))
            }
        }
    }

    override fun result(): JsonObject {
        val content = blocks.map { (index, block) ->
            val out = block.toMutableMap()
            texts[index]?.let { out["text"] = JsonPrimitive(it.toString()) }
            thoughts[index]?.let { out["thinking"] = JsonPrimitive(it.toString()) }
            inputs[index]?.takeUnless { it.isEmpty }?.let { out["input"] = JsonPrimitive(it.toString()) }
            JsonObject(out)
        }
        val reported = if (usage.isEmpty()) emptyMap() else mapOf("usage" to JsonObject(usage))
        return JsonObject(data + reported + ("content" to JsonArray(content)))
    }
}

private val messages = Endpoint(
    operation = "chat",
    request = { body ->
        parts(body["system"]) to
            body.objects("messages").map { AiMessage(it.text("role") ?: "unknown", parts(it["content"])) }
    },
    response = ::messagesResponse,
    stream = ::MessagesCollector,
)

internal fun anthropicEndpoint(path: List<String>): Endpoint? {
    val segments = path.flatMap { it.split('/') }.filter { it.isNotEmpty() }
    return if (segments.lastOrNull() == "messages") messages else null
}
