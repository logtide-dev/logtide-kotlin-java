package dev.logtide.sdk.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContentTest : AiTest() {

    private fun record(messages: List<AiMessage>, capture: Boolean = true): String? {
        startAiCall(AiCallInfo(model = "m", captureContent = capture, inputMessages = messages)).end()
        return span().string("gen_ai.input.messages")
    }

    private fun toolResult(result: Any): String =
        record(listOf(AiMessage("tool", listOf(AiPart.toolCallResponse("t1", result)))))!!

    @Test
    fun `content is off by default`() {
        startAiCall(
            AiCallInfo(
                model = "m",
                inputMessages = listOf(AiMessage("user", listOf(AiPart.text("MARKER")))),
                systemInstructions = listOf(AiPart.text("MARKER")),
            )
        ).use { it.recordResponse(AiResponse(outputMessages = listOf(AiMessage("assistant", listOf(AiPart.text("MARKER")))))) }

        assertFalse(span().dump().contains("MARKER"))
    }

    @Test
    fun `A09 messages keep the OpenTelemetry shape`() {
        val json = record(listOf(AiMessage("user", listOf(AiPart.text("hi, see https://example.com/page")))))
        assertEquals(
            """[{"role":"user","parts":[{"type":"text","content":"hi, see https://example.com/page"}]}]""",
            json,
        )
    }

    @Test
    fun `files and links in tool results are replaced in every spelling`() {
        val data = "QUJD".repeat(20)
        val link = "https://files.example.com/SECRET"
        val spellings: List<Any> = listOf(
            mapOf("type" to "image", "source" to mapOf("type" to "base64", "media_type" to "image/png", "data" to data)),
            mapOf("type" to "image", "source" to mapOf("type" to "url", "url" to link)),
            mapOf("type" to "document", "source" to mapOf("type" to "text", "media_type" to "text/plain", "data" to data)),
            mapOf("type" to "image_url", "image_url" to mapOf("url" to link)),
            mapOf("type" to "input_image", "image_url" to link),
            mapOf("type" to "input_file", "file_url" to link),
            mapOf("type" to "input_file", "filename" to "a.pdf", "file_data" to "data:application/pdf;base64,$data"),
            mapOf("type" to "file", "file" to mapOf("file_data" to data)),
            mapOf("type" to "input_audio", "input_audio" to mapOf("data" to data, "format" to "wav")),
            mapOf("type" to "resource", "resource" to mapOf("uri" to link, "blob" to data, "mimeType" to "application/pdf")),
            mapOf("type" to "resource_link", "uri" to link, "name" to "x"),
            mapOf("type" to "audio", "data" to data, "mimeType" to "audio/wav"),
            mapOf("mimeType" to "image/png", "data" to data),
            mapOf("inlineData" to mapOf("mimeType" to "image/png", "data" to data)),
            mapOf("fileData" to mapOf("fileUri" to link)),
            mapOf("imageUrl" to link),
            mapOf("image_url" to link),
            mapOf("fileUrl" to link),
            mapOf("file_url" to link),
            mapOf("type" to "search_result", "source" to link, "title" to "t"),
            mapOf("type" to "web_search_result", "url" to link),
            mapOf("type" to "text", "text" to "ok", "citations" to listOf(mapOf("type" to "web_search_result_location", "url" to link))),
            "data:image/png;base64,$data",
            "see data:image/png;base64,$data inline",
            """{"type":"image","source":{"type":"url","url":"$link"}}""",
            """[{"image_url":"$link"}]""",
            data.repeat(10),
        )
        for (spelling in spellings) {
            for (value in listOf(spelling, listOf(spelling), mapOf("nested" to listOf(mapOf("deep" to spelling))))) {
                exported.spans.clear()
                val json = toolResult(value)
                assertFalse(json.contains("SECRET"), "link left in $spelling: $json")
                assertFalse(json.contains("QUJDQUJD"), "bytes left in $spelling: $json")
            }
        }
    }

    @Test
    fun `a URL inside ordinary text stays`() {
        val json = toolResult(listOf(mapOf("type" to "text", "text" to "go to https://example.com/x")))
        assertTrue("https://example.com/x" in json)
    }

    @Test
    fun `long text without spaces in a message is text, not a file`() {
        val word = "a".repeat(600)
        assertTrue(word in record(listOf(AiMessage("user", listOf(AiPart.text(word)))))!!)
    }

    @Test
    fun `over the limit the oldest messages go first and the JSON stays valid`() {
        val json = record((0..30).map { AiMessage("user", listOf(AiPart.text("m$it " + "x".repeat(1000)))) })!!
        assertTrue(json.length <= 10_240)
        val messages = Json.parseToJsonElement(json).jsonArray
        val first = messages.first().jsonObject.getValue("parts").jsonArray.first().jsonObject
        assertTrue("earlier messages omitted" in first.getValue("content").jsonPrimitive.content)
        assertTrue("m30 " in messages.last().toString())
    }

    @Test
    fun `one huge message is shortened and stays valid JSON`() {
        val json = record(listOf(AiMessage("user", listOf(AiPart.text("\"é\\".repeat(20_000))))))!!
        assertTrue(json.length <= 10_240)
        Json.parseToJsonElement(json)
    }

    @Test
    fun `tool arguments that are not captured are not serialised`() {
        val boobyTrapped = object {
            override fun toString(): String = error("read")
        }
        startAiCall(AiCallInfo(operation = "execute_tool", toolName = "t", toolArguments = boobyTrapped)).end()
        assertNull(span().string("gen_ai.tool.call.arguments"))
    }
}
