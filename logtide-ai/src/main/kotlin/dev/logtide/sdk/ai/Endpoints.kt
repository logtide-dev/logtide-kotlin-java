package dev.logtide.sdk.ai

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Collects stream events into the shape [Endpoint.response] reads. */
internal interface Collector {
    fun add(event: JsonObject)
    fun result(): JsonObject
}

/** How to read the requests and answers of one API. */
internal class Endpoint(
    val operation: String,
    /** System instructions and messages of a request body; only called with content on. */
    val request: (JsonObject) -> Pair<List<AiPart>, List<AiMessage>>,
    val response: (Call, JsonObject) -> Unit,
    val stream: (capture: Boolean) -> Collector,
)

/** The text of a streamed block, kept up to well over what is exported. */
internal class Growing {
    private val text = StringBuilder()
    fun add(delta: String?) {
        if (delta != null && text.length < 32 * 1024) text.append(delta)
    }
    val isEmpty: Boolean get() = text.isEmpty()
    override fun toString() = text.toString()
}

internal fun textPart(content: String?): List<AiPart> =
    if (content.isNullOrEmpty()) emptyList() else listOf(AiPart.text(content))

/** Tool arguments arrive as JSON text from some providers; they are stored as JSON. */
internal fun arguments(value: JsonElement?): JsonElement? = value.text?.let { parseJson(it) ?: value } ?: value

/** An image or a file block: its kind, type and size; never its bytes or its link. */
internal fun filePart(modality: String, block: JsonObject): AiPart {
    val reduced = Content.scrub(block).obj
    val size = reduced.long("size")
    val linked = Regex("\"(url|uri|image_url|file_url)\"").containsMatchIn(block.toString())
    val kind = if (size != null) "blob" else if (linked) "uri" else "file"
    return AiPart(
        kind,
        buildMap {
            put("modality", modality)
            reduced.text("mime_type")?.let { put("mime_type", it) }
            if (size != null) put("size", size)
        },
    )
}

internal fun otherPart(type: String?): List<AiPart> = listOf(AiPart(type ?: "unknown"))

internal fun string(value: String?): JsonPrimitive? = value?.let(::JsonPrimitive)
