package dev.logtide.sdk.ai

import dev.logtide.sdk.ActiveTraceContext
import dev.logtide.sdk.Scope
import dev.logtide.sdk.ScopeContext
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManualCallTest : AiTest() {

    @Test
    fun `A14 records model, usage and response`() {
        val call = startAiCall(AiCallInfo(provider = "mistral", model = "mistral-large"))
        call.recordUsage(AiUsage(inputTokens = 10, outputTokens = 4))
        call.recordResponse(AiResponse(model = "mistral-large-2", id = "r1", finishReasons = listOf("stop")))
        call.end()
        call.end()

        val span = span()
        assertEquals("chat mistral-large", span.name)
        assertEquals(SpanKind.CLIENT, span.kind)
        assertEquals("chat", span.string("gen_ai.operation.name"))
        assertEquals("mistral", span.string("gen_ai.provider.name"))
        assertEquals("mistral-large", span.string("gen_ai.request.model"))
        assertEquals("mistral-large-2", span.string("gen_ai.response.model"))
        assertEquals("r1", span.string("gen_ai.response.id"))
        assertEquals(listOf("stop"), span.strings("gen_ai.response.finish_reasons"))
        assertEquals(10, span.long("gen_ai.usage.input_tokens"))
        assertEquals(4, span.long("gen_ai.usage.output_tokens"))
        assertNull(span.long("gen_ai.usage.cache_read.input_tokens"))
        assertFalse(span.parentSpanContext.isValid)
    }

    @Test
    fun `A14 records an error without its message`() {
        startAiCall(AiCallInfo(model = "m")).use { it.recordError(IllegalStateException("the prompt was MARKER")) }

        val span = span()
        assertEquals("IllegalStateException", span.string("error.type"))
        assertEquals(StatusCode.ERROR, span.status.statusCode)
        assertEquals("IllegalStateException", span.events.single().attributes.asMap().values.single())
        assertFalse(span.dump().contains("MARKER"))
    }

    @Test
    fun `a tool run by the application is an internal execute_tool span`() {
        val info = AiCallInfo(operation = "execute_tool", toolName = "weather", toolArguments = """{"city":"Rome"}""")
        startAiCall(info).use { it.recordResponse(AiResponse(toolResult = "sunny")) }
        startAiCall(info.copy(captureContent = true)).use { it.recordResponse(AiResponse(toolResult = "sunny")) }

        val (off, on) = spans(2)
        assertEquals("execute_tool weather", off.name)
        assertEquals(SpanKind.INTERNAL, off.kind)
        assertEquals("weather", off.string("gen_ai.tool.name"))
        assertNull(off.string("gen_ai.tool.call.arguments"))
        assertNull(off.string("gen_ai.tool.call.result"))
        assertEquals("""{"city":"Rome"}""", on.string("gen_ai.tool.call.arguments"))
        assertEquals("sunny", on.string("gen_ai.tool.call.result"))
    }

    @Test
    fun `A10 conversation id follows concurrent coroutines`() = runBlocking {
        listOf("a", "b", "c").map { id ->
            async(Dispatchers.Default) {
                withConversationSuspend(id) {
                    delay(20)
                    async(Dispatchers.IO) { startAiCall(AiCallInfo(model = id)).end() }.await()
                }
            }
        }.awaitAll()

        spans(3).forEach { assertEquals(it.string("gen_ai.request.model"), it.string("gen_ai.conversation.id")) }
    }

    @Test
    fun `A10 the id given to the call wins over withConversation`() {
        withConversation("outer") {
            startAiCall(AiCallInfo(model = "explicit", conversationId = "mine")).end()
            startAiCall(AiCallInfo(model = "inherited")).end()
        }
        startAiCall(AiCallInfo(model = "none")).end()

        val ids = spans(3).associate { it.string("gen_ai.request.model") to it.string("gen_ai.conversation.id") }
        assertEquals<Map<String?, String?>>(mapOf("explicit" to "mine", "inherited" to "outer", "none" to null), ids)
    }

    @Test
    fun `parent is the given scope, then the active span, then the current scope`() {
        val given = Scope().apply { setTraceContext("a".repeat(32), "1".repeat(16)) }
        val current = Scope().apply { setTraceContext("b".repeat(32), "2".repeat(16)) }
        ScopeContext.activate(current)
        try {
            startAiCall(AiCallInfo(model = "given", scope = given)).end()
            startAiCall(AiCallInfo(model = "current")).end()
        } finally {
            ScopeContext.clear()
        }
        startAiCall(AiCallInfo(model = "new")).end()

        val byModel = spans(3).associateBy { it.string("gen_ai.request.model") }
        assertEquals("1".repeat(16), byModel.getValue("given").parentSpanId)
        assertEquals("b".repeat(32), byModel.getValue("current").traceId)
        assertEquals("2".repeat(16), byModel.getValue("current").parentSpanId)
        assertFalse(byModel.getValue("new").parentSpanContext.isValid)
    }

    @Test
    fun `A11 without an initialised SDK the handle does nothing`() {
        ActiveTraceContext.reset()
        startAiCall(AiCallInfo(model = "m")).use {
            it.recordUsage(AiUsage(inputTokens = 1))
            it.recordError(RuntimeException())
        }
        assertTrue(spans(0).isEmpty())
    }

    @Test
    fun `no more than 1000 calls are kept open, the oldest is dropped unexported`() {
        val calls = (0..1000).map { startAiCall(AiCallInfo(model = "m$it")) }
        calls.forEach { it.end() }
        val names = spans(1000).map { it.name }
        assertFalse("chat m0" in names)
    }
}
