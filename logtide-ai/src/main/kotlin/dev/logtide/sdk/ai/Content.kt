package dev.logtide.sdk.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Message content in the OpenTelemetry GenAI JSON shape, with images and files
 * reduced to their type and size, their links removed at any depth, and each
 * attribute kept under a length limit. Nothing here runs unless content capture
 * is on.
 */
internal object Content {

    const val MAX_LENGTH = 10_240
    private const val CUT = "…[truncated]"
    private const val MAX_DEPTH = 40

    /** Shortest unbroken base64 run taken for a file. */
    private const val LONG_BINARY = 512

    private val DATA_URL = Regex("data:([\\w.+-]+/[\\w.+-]+)?(?:;[\\w.+-]+=[^;,\\s\"']*)*;base64,([A-Za-z0-9+/=_-]+)")
    private val BASE64 = Regex("^[A-Za-z0-9+/_\\r\\n-]+={0,2}$")

    // names are compared in lower case without `_` and `-`, so every spelling matches
    private val FILE_TYPES = setOf(
        "blob", "uri", "url", "base64", "file", "image", "imageurl", "inputimage", "outputimage", "document",
        "audio", "inputaudio", "outputaudio", "video", "inputvideo", "inputfile", "outputfile", "resource",
        "resourcelink", "link", "containerupload", "inlinedata", "filedata", "imagefile", "screenshot",
        "computerscreenshot",
    )
    private val BYTE_KEYS = setOf("data", "blob", "bytes", "filedata", "b64json")
    private val FILE_KEYS = BYTE_KEYS + setOf(
        "content", "uri", "url", "href", "imageurl", "fileurl", "audiourl", "videourl", "fileuri", "fileid",
        "source", "file", "inputaudio", "resource",
    )
    private val TYPE_KEYS = setOf("mediatype", "mimetype", "contenttype")

    /** Keys that name the link of a file wherever they are. */
    private val LINK_KEYS = setOf("imageurl", "fileurl", "audiourl", "videourl", "fileuri", "downloadurl")

    /** Parts that point at a web page next to ordinary text. */
    private val LINK_PARTS = setOf("searchresult", "websearchresult", "webfetchresult")

    private fun norm(name: String) = name.lowercase().replace("_", "").replace("-", "")

    /** Any value as the JSON it stands for; what cannot be read is named, never printed. */
    fun toJson(value: Any?, depth: Int = 0): JsonElement = when {
        depth > MAX_DEPTH -> JsonPrimitive("[too deep]")
        value == null -> JsonNull
        else -> attempt { convert(value, depth) } ?: JsonPrimitive("[unreadable ${value.javaClass.simpleName}]")
    }

    private fun convert(value: Any, depth: Int): JsonElement? = when {
        value is JsonElement -> value
        value is CharSequence || value is Char -> JsonPrimitive(value.toString())
        value is Number -> JsonPrimitive(value)
        value is Boolean -> JsonPrimitive(value)
        value is Enum<*> -> JsonPrimitive(value.name)
        value is java.time.temporal.TemporalAccessor || value is java.util.UUID -> JsonPrimitive(value.toString())
        // a link or a file, not its text
        value is java.net.URI || value is java.net.URL -> jsonObject("type" to JsonPrimitive("uri"))
        value is java.io.File || value is java.nio.file.Path -> jsonObject("type" to JsonPrimitive("file"))
        value is java.util.Optional<*> -> toJson(value.orElse(null), depth + 1)
        value is AiPart -> JsonObject(
            buildMap {
                put("type", JsonPrimitive(value.type))
                value.fields.forEach { (k, v) -> if (v != null) put(k, toJson(v, depth + 1)) }
            }
        )
        // Jackson's tree and the clients' own values: recognised by name, both are optional
        isA(value, "com.fasterxml.jackson.databind.JsonNode") -> parseJson(value.toString())
        providerOf(value) != null -> serialised(value, providerOf(value))
        value is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to toJson(it.value, depth + 1) })
        value is Iterable<*> -> JsonArray(value.map { toJson(it, depth + 1) })
        value is Array<*> -> JsonArray(value.map { toJson(it, depth + 1) })
        value is ByteArray -> JsonObject(
            mapOf("type" to JsonPrimitive("blob"), "size" to JsonPrimitive(value.size))
        )
        value.javaClass.isRecord -> JsonObject(
            value.javaClass.recordComponents.associate {
                it.name to toJson(it.accessor.apply { isAccessible = true }.invoke(value), depth + 1)
            }
        )
        else -> serialised(value, null)
    }

    private fun isA(value: Any, name: String) =
        generateSequence<Class<*>>(value.javaClass) { it.superclass }.any { it.name == name }

    private fun providerOf(value: Any): String? =
        listOf("com.openai", "com.anthropic").firstOrNull { value.javaClass.name.startsWith("$it.") }

    /** Through Jackson when the application has it: the client's own mapper for its classes. */
    private fun serialised(value: Any, provider: String?): JsonElement? = attempt {
        val loader = value.javaClass.classLoader ?: Content::class.java.classLoader
        val mapper = if (provider != null) {
            Class.forName("$provider.core.ObjectMappers", true, loader).getMethod("jsonMapper").invoke(null)
        } else {
            Class.forName("com.fasterxml.jackson.databind.ObjectMapper", true, Content::class.java.classLoader)
                .getConstructor().newInstance()
        }
        val write = mapper.javaClass.getMethod("writeValueAsString", Any::class.java)
        parseJson(write.invoke(mapper, value) as String)
    }

    private fun base64Size(data: String) = data.trimEnd('=').length * 3L / 4

    /** [data] is true for what a tool was given or answered, where a bare file may be a plain string. */
    private fun scrubText(text: String, data: Boolean = false): String {
        if (data && text.length >= LONG_BINARY && BASE64.matches(text)) return "[binary data, ${base64Size(text)} bytes]"
        if (";base64," !in text) return text
        return DATA_URL.replace(text) { "[file ${it.groupValues[1]}, ${base64Size(it.groupValues[2])} bytes]" }
    }

    private fun string(value: JsonElement?): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * Reduce files and links at any depth. With [parts] false (the arguments of a
     * tool) only file bytes are replaced.
     */
    fun scrub(value: JsonElement, parts: Boolean = true, data: Boolean = false, depth: Int = 0): JsonElement = when {
        depth > MAX_DEPTH -> JsonPrimitive("[too deep]")
        value is JsonArray -> JsonArray(value.map { scrub(it, parts, data, depth + 1) })
        value is JsonObject -> scrubObject(value, parts, data, depth)
        value is JsonPrimitive && value.isString -> JsonPrimitive(scrubString(value.content, parts, data, depth))
        else -> value
    }

    /** A string may be JSON itself, as tool results often are: files in there are found too. */
    private fun scrubString(text: String, parts: Boolean, data: Boolean, depth: Int): String {
        val start = text.trimStart().firstOrNull()
        if (parts && (start == '{' || start == '[')) {
            val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull()
            if (parsed is JsonObject || parsed is JsonArray) {
                val scrubbed = scrub(parsed, true, data, depth + 1)
                return if (scrubbed == parsed) scrubText(text, data) else scrubbed.toString()
            }
        }
        return scrubText(text, data)
    }

    private fun scrubObject(value: JsonObject, parts: Boolean, data: Boolean, depth: Int): JsonElement {
        val names = value.keys.associateBy(::norm)
        val type = string(value["type"])?.let(::norm)
        if (parts) {
            val typed = names.keys.any { it in TYPE_KEYS }
            val isFile = (type in FILE_TYPES && names.keys.any { it in FILE_KEYS }) ||
                (typed && names.keys.any { it in BYTE_KEYS || it == "uri" || it == "url" || it == "fileuri" }) ||
                // a resource embedded in an MCP tool result, with or without a type
                ("uri" in names && ("text" in names || "blob" in names))
            if (isFile) return reduce(value)
        }
        val linkPart = parts && type != null &&
            (type in LINK_PARTS || type.endsWith("location") || type.endsWith("citation"))
        val toolCall = type == "toolcall" || type == "tooluse" || type == "functioncall"
        val toolAnswer = type == "toolcallresponse" || type == "toolresult" || type == "functioncalloutput"
        val out = LinkedHashMap<String, JsonElement>()
        for ((key, item) in value) {
            val name = norm(key)
            val text = string(item)
            when {
                linkPart && (name == "url" || name == "source" || name == "uri" || name == "encryptedcontent") -> {}
                parts && name in LINK_KEYS -> {
                    if (text != null && text.startsWith("data:")) out[key] = JsonPrimitive(scrubText(text))
                }
                text != null && (name == "filedata" || name == "b64json") ->
                    out[key] = JsonPrimitive("[binary data, ${base64Size(text.substringAfter(','))} bytes]")
                // a block of text is ordinary text
                text != null && type == "text" -> out[key] = JsonPrimitive(scrubText(text))
                else -> {
                    val isArguments = toolCall && (name == "arguments" || name == "input")
                    val isAnswer = toolAnswer && (name == "response" || name == "content" || name == "output")
                    out[key] = scrub(item, parts && !isArguments, data || isArguments || isAnswer, depth + 1)
                }
            }
        }
        return JsonObject(out)
    }

    /** A part holding a file or a link: what it is and how big, nothing else. */
    private fun reduce(part: JsonObject): JsonObject {
        // the bytes may sit one level down: `source`, `file`, `image_url`, ...
        val holders = listOf(part) + part.values.filterIsInstance<JsonObject>()
        var mimeType: String? = null
        var size: Long? = (part["size"] as? JsonPrimitive)?.content?.toLongOrNull()
        for (holder in holders) {
            val isText = string(holder["type"]) == "text"
            for ((key, item) in holder) {
                val text = string(item) ?: continue
                val name = norm(key)
                if (name in TYPE_KEYS) mimeType = mimeType ?: text
                if (size != null) continue
                if (text.startsWith("data:")) {
                    val match = DATA_URL.find(text) ?: continue
                    mimeType = mimeType ?: match.groupValues[1].takeIf { it.isNotEmpty() }
                    size = base64Size(match.groupValues[2])
                } else if (name in BYTE_KEYS || (name == "text" && holder.keys.any { norm(it) == "uri" })) {
                    // the `data` of a text source is the text itself, not base64
                    size = if (isText || name == "text") text.toByteArray().size.toLong() else base64Size(text)
                }
            }
        }
        return JsonObject(
            buildMap {
                put("type", JsonPrimitive(string(part["type"]) ?: "blob"))
                string(part["modality"])?.let { put("modality", JsonPrimitive(it)) }
                mimeType?.let { put("mime_type", JsonPrimitive(it)) }
                size?.let { put("size", JsonPrimitive(it)) }
            }
        )
    }

    private fun message(message: AiMessage) = JsonObject(
        buildMap {
            put("role", JsonPrimitive(message.role))
            put("parts", scrub(JsonArray(message.parts.map { toJson(it) })))
            message.finishReason?.let { put("finish_reason", JsonPrimitive(it)) }
        }
    )

    private fun clamp(value: JsonElement, max: Int): JsonElement = when {
        value is JsonArray -> JsonArray(value.map { clamp(it, max) })
        value is JsonObject -> JsonObject(value.mapValues { clamp(it.value, max) })
        value is JsonPrimitive && value.isString && value.content.length > max ->
            JsonPrimitive(cut(value.content, max))
        else -> value
    }

    private fun cut(text: String, max: Int): String {
        // do not leave half of a surrogate pair behind
        val end = if (text[max - 1].isHighSurrogate()) max - 1 else max
        return text.substring(0, end) + CUT
    }

    /** Shorten the strings of [value] until its JSON fits; the result is always valid JSON. */
    private fun shrink(value: JsonElement, fallback: String): String {
        var max = MAX_LENGTH / 2
        while (max >= 32) {
            val json = clamp(value, max).toString()
            if (json.length <= MAX_LENGTH) return json
            max /= 2
        }
        return fallback
    }

    /** Messages as JSON: the oldest go first, then long strings are shortened. */
    fun messages(input: List<AiMessage>): String {
        val messages = input.map(::message)
        val sizes = messages.map { it.toString().length + 1 }
        var total = sizes.sum() + 1
        if (total <= MAX_LENGTH) return JsonArray(messages).toString()

        var dropped = 0
        // room for the note that replaces the dropped messages
        while (dropped < messages.size - 1 && total + 128 > MAX_LENGTH) total -= sizes[dropped++]
        val kept = messages.drop(dropped).toMutableList()
        if (dropped > 0) {
            kept.add(0, message(AiMessage("system", listOf(AiPart.text("[$dropped earlier messages omitted]")))))
        }
        val trimmed = JsonArray(kept).toString()
        if (trimmed.length <= MAX_LENGTH) return trimmed
        return shrink(JsonArray(kept), """[{"role":"system","parts":[{"type":"text","content":"[truncated]"}]}]""")
    }

    fun parts(input: List<AiPart>): String {
        val json = scrub(JsonArray(input.map { toJson(it) }))
        val text = json.toString()
        return if (text.length <= MAX_LENGTH) text else shrink(json, """[{"type":"text","content":"[truncated]"}]""")
    }

    fun text(value: String): String = if (value.length <= MAX_LENGTH) value else cut(value, MAX_LENGTH - CUT.length)

    /** Tool arguments or a tool result: text as it is, anything else as JSON. */
    fun value(input: Any, isResult: Boolean): String {
        val json = scrub(toJson(input), isResult, data = true)
        if (json is JsonPrimitive && json.isString) return text(json.content)
        val encoded = json.toString()
        return if (encoded.length <= MAX_LENGTH) encoded else shrink(json, "\"[truncated]\"")
    }
}
