package dev.logtide.sdk.ai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** A content block of the chat completions or responses API. */
private fun part(block: JsonObject): List<AiPart> = when (val type = block.text("type")) {
    "text", "input_text", "output_text" -> textPart(block.text("text"))
    "refusal" -> textPart(block.text("refusal"))
    "image_url", "input_image" -> listOf(filePart("image", block))
    "input_audio" -> listOf(filePart("audio", block))
    "file", "input_file" -> listOf(filePart("file", block))
    else -> otherPart(type)
}

private fun parts(content: JsonElement?): List<AiPart> =
    content.text?.let(::textPart) ?: (content as? JsonArray)?.filterIsInstance<JsonObject>()?.flatMap(::part).orEmpty()

private fun toolResponse(id: String?, response: JsonElement?): AiPart =
    AiPart.toolCallResponse(id, response.takeUnless { it == JsonNull })

private fun chatMessage(message: JsonObject, role: String = message.text("role") ?: "unknown"): AiMessage {
    if (role == "tool" || role == "function") {
        val id = message.text("tool_call_id") ?: message.text("name")
        return AiMessage(role, listOf(toolResponse(id, message["content"])))
    }
    val out = (parts(message["content"]) + textPart(message.text("refusal"))).toMutableList()
    message.obj("audio")?.let { audio ->
        out.add(filePart("audio", jsonObject("type" to string("input_audio"), "data" to audio["data"])))
        out.addAll(textPart(audio.text("transcript")))
    }
    for (call in message.objects("tool_calls")) {
        val function = call.obj("function") ?: call.obj("custom")
        val input = function?.get("arguments") ?: function?.get("input")
        out.add(AiPart.toolCall(call.text("id"), function.text("name"), arguments(input)))
    }
    message.obj("function_call")?.let {
        out.add(AiPart.toolCall(null, it.text("name"), arguments(it["arguments"])))
    }
    return AiMessage(role, out)
}

/** An item of the responses API input or output. */
private fun item(entry: JsonObject): AiMessage = when (val type = entry.text("type")) {
    null, "message" -> AiMessage(entry.text("role") ?: "unknown", parts(entry["content"]))
    "function_call", "custom_tool_call" -> AiMessage(
        "assistant",
        listOf(AiPart.toolCall(entry.text("call_id"), entry.text("name"), arguments(entry["arguments"] ?: entry["input"]))),
    )
    "function_call_output", "custom_tool_call_output" ->
        AiMessage("tool", listOf(toolResponse(entry.text("call_id"), entry["output"])))
    "reasoning" -> AiMessage(
        "assistant",
        entry.objects("summary").mapNotNull { s -> s.text("text")?.let(AiPart::reasoning) },
    )
    // other tools and references: only their kind
    else -> AiMessage("assistant", otherPart(type))
}

private fun usage(call: Call, usage: JsonObject?, input: String, output: String, details: String) {
    if (usage == null) return
    val cache = usage.obj(details)
    call.recordUsage(
        AiUsage(usage.long(input), usage.long(output), cache.long("cached_tokens"), cache.long("cache_write_tokens"))
    )
}

private fun chatResponse(call: Call, data: JsonObject) {
    usage(call, data.obj("usage"), "prompt_tokens", "completion_tokens", "prompt_tokens_details")
    val choices = data.objects("choices")
    val output = if (!call.captureContent) null else choices.mapNotNull { choice ->
        val message = choice.obj("message") ?: return@mapNotNull null
        val converted = chatMessage(message, message.text("role") ?: "assistant")
        converted.takeIf { it.parts.isNotEmpty() }?.copy(finishReason = choice.text("finish_reason"))
    }
    call.recordResponse(
        AiResponse(data.text("model"), data.text("id"), choices.mapNotNull { it.text("finish_reason") }, output)
    )
}

private class ChatCollector(private val capture: Boolean) : Collector {
    private class Tool(var id: JsonElement? = null, var name: JsonElement? = null, val arguments: Growing = Growing())
    private class Choice(
        var finishReason: JsonElement? = null,
        val content: Growing = Growing(),
        val refusal: Growing = Growing(),
        val tools: MutableMap<Long, Tool> = sortedMapOf(),
    )

    private val head = mutableMapOf<String, JsonElement>()
    private val choices = sortedMapOf<Long, Choice>()

    override fun add(event: JsonObject) {
        for (key in listOf("id", "model", "usage")) {
            event[key]?.takeUnless { it == JsonNull }?.let { head[key] = it }
        }
        for (piece in event.objects("choices")) {
            val choice = choices.getOrPut(piece.long("index") ?: 0) { Choice() }
            piece["finish_reason"]?.takeUnless { it == JsonNull }?.let { choice.finishReason = it }
            val delta = piece.obj("delta")
            if (!capture || delta == null) continue
            choice.content.add(delta.text("content"))
            choice.refusal.add(delta.text("refusal"))
            for (call in delta.objects("tool_calls")) {
                val tool = choice.tools.getOrPut(call.long("index") ?: 0) { Tool() }
                call["id"]?.let { tool.id = it }
                call.obj("function")?.get("name")?.let { tool.name = it }
                tool.arguments.add(call.obj("function").text("arguments"))
            }
        }
    }

    override fun result(): JsonObject {
        val out = choices.values.map { choice ->
            val tools = choice.tools.values.map {
                jsonObject(
                    "id" to it.id,
                    "function" to jsonObject("name" to it.name, "arguments" to string(it.arguments.toString())),
                )
            }
            jsonObject(
                "finish_reason" to choice.finishReason,
                "message" to jsonObject(
                    "role" to string("assistant"),
                    "content" to string(choice.content.toString()),
                    "refusal" to string(choice.refusal.toString()),
                    "tool_calls" to JsonArray(tools),
                ),
            )
        }
        return JsonObject(head + ("choices" to JsonArray(out)))
    }
}

private val chatCompletions = Endpoint(
    operation = "chat",
    request = { body -> emptyList<AiPart>() to body.objects("messages").map { chatMessage(it) } },
    response = ::chatResponse,
    stream = ::ChatCollector,
)

private fun responsesResponse(call: Call, data: JsonObject) {
    usage(call, data.obj("usage"), "input_tokens", "output_tokens", "input_tokens_details")
    // the API has no finish reason: an incomplete answer says why, a finished one that it is
    val status = data.text("status")
    val reason = when (status) {
        "incomplete" -> data.obj("incomplete_details").text("reason") ?: status
        "completed" -> status
        else -> null
    }
    var output: List<AiMessage>? = null
    if (call.captureContent) {
        val out = data.objects("output").flatMap { item(it).parts }
        if (out.isNotEmpty()) output = listOf(AiMessage("assistant", out, reason))
    }
    call.recordResponse(AiResponse(data.text("model"), data.text("id"), listOfNotNull(reason), output))
}

private class ResponsesCollector(private val capture: Boolean) : Collector {
    private var response = JsonObject(emptyMap())
    private val items = sortedMapOf<Long, JsonObject>()
    private val texts = sortedMapOf<Long, Pair<String, Growing>>()
    private val arguments = sortedMapOf<Long, Growing>()

    override fun add(event: JsonObject) {
        event.obj("response")?.let {
            response = it
            return
        }
        if (!capture) return
        val index = event.long("output_index") ?: return
        when (event.text("type")) {
            "response.output_item.added", "response.output_item.done" -> event.obj("item")?.let { items[index] = it }
            "response.output_text.delta" -> text(index, "output_text", event.text("delta"))
            "response.refusal.delta" -> text(index, "refusal", event.text("delta"))
            "response.function_call_arguments.delta" ->
                arguments.getOrPut(index) { Growing() }.add(event.text("delta"))
        }
    }

    private fun text(index: Long, type: String, delta: String?) =
        texts.getOrPut(index) { type to Growing() }.second.add(delta)

    override fun result(): JsonObject {
        if (response.list("output").isNotEmpty()) return response
        val output = (items.keys + texts.keys).sorted().map { index ->
            var entry = items[index] ?: jsonObject("type" to string("message"), "role" to string("assistant"))
            texts[index]?.let { (type, text) ->
                val field = if (type == "refusal") "refusal" else "text"
                val block = jsonObject("type" to string(type), field to string(text.toString()))
                entry = JsonObject(entry + ("content" to JsonArray(listOf(block))))
            }
            arguments[index]?.let { entry = JsonObject(entry + ("arguments" to string(it.toString())!!)) }
            entry
        }
        return JsonObject(response + ("output" to JsonArray(output)))
    }
}

private val responses = Endpoint(
    operation = "chat",
    request = { body ->
        textPart(body.text("instructions")) to
            (body.text("input")?.let { listOf(AiMessage("user", textPart(it))) } ?: body.objects("input").map(::item))
    },
    response = ::responsesResponse,
    stream = ::ResponsesCollector,
)

private class CompletionCollector(private val capture: Boolean) : Collector {
    private val head = mutableMapOf<String, JsonElement>()
    private val text = Growing()
    private var finishReason: JsonElement? = null

    override fun add(event: JsonObject) {
        for (key in listOf("id", "model", "usage")) {
            event[key]?.takeUnless { it == JsonNull }?.let { head[key] = it }
        }
        for (choice in event.objects("choices")) {
            choice["finish_reason"]?.takeUnless { it == JsonNull }?.let { finishReason = it }
            if (capture) text.add(choice.text("text"))
        }
    }

    override fun result(): JsonObject {
        val choice = jsonObject("finish_reason" to finishReason, "text" to string(text.toString()))
        return JsonObject(head + ("choices" to JsonArray(listOf(choice))))
    }
}

private val textCompletions = Endpoint(
    operation = "text_completion",
    request = { body -> emptyList<AiPart>() to listOf(AiMessage("user", textPart(body.text("prompt")))) },
    response = { call, data ->
        usage(call, data.obj("usage"), "prompt_tokens", "completion_tokens", "prompt_tokens_details")
        val choices = data.objects("choices")
        val output = if (!call.captureContent) null else choices.map {
            AiMessage("assistant", textPart(it.text("text")), it.text("finish_reason"))
        }
        call.recordResponse(
            AiResponse(data.text("model"), data.text("id"), choices.mapNotNull { it.text("finish_reason") }, output)
        )
    },
    stream = ::CompletionCollector,
)

private val embeddings = Endpoint(
    operation = "embeddings",
    // the input of an embedding is not a conversation: never recorded
    request = { emptyList<AiPart>() to emptyList() },
    response = { call, data ->
        data.obj("usage")?.let { call.recordUsage(AiUsage(inputTokens = it.long("prompt_tokens"))) }
        call.recordResponse(AiResponse(model = data.text("model")))
    },
    stream = ::CompletionCollector,
)

internal fun openAiEndpoint(path: List<String>): Endpoint? {
    val segments = path.flatMap { it.split('/') }.filter { it.isNotEmpty() }
    return when (segments.lastOrNull()) {
        "completions" -> if (segments.getOrNull(segments.size - 2) == "chat") chatCompletions else textCompletions
        "responses" -> responses
        "embeddings" -> embeddings
        else -> null
    }
}
