package dev.logtide.sdk.ai

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.BadRequestException
import com.anthropic.errors.SseException
import com.anthropic.helpers.BetaRunnableTool
import com.anthropic.helpers.MessageAccumulator
import com.anthropic.models.beta.messages.BetaTool
import com.anthropic.models.beta.messages.BetaToolResultBlockParam
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.Model
import dev.logtide.sdk.ActiveTraceContext
import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.api.trace.StatusCode
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import java.util.function.Supplier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.anthropic.models.beta.messages.MessageCreateParams as BetaParams
import com.anthropic.models.beta.messages.ThreadCreateParams

class AnthropicTest : AiTest() {

    private fun raw(retries: Int = 0): AnthropicClient =
        AnthropicOkHttpClient.builder().baseUrl(url).apiKey("test").maxRetries(retries).build()

    private fun client(options: AiOptions = AiOptions()) = wrapAnthropic(raw(), options)

    private fun params(prompt: String = "hello") =
        MessageCreateParams.builder().model(Model.of("claude-test")).maxTokens(100).system("be brief")
            .addUserMessage(prompt).build()

    private fun betaParams() =
        BetaParams.builder().model("claude-test").maxTokens(100).addUserMessage("weather?").build()

    private fun message(
        content: String = """[{"type":"text","text":"hi there"}]""",
        stop: String = "end_turn",
        usage: String = """{"input_tokens":10,"output_tokens":7,"cache_read_input_tokens":60,"cache_creation_input_tokens":30}""",
    ) = """{"id":"msg_1","type":"message","role":"assistant","model":"claude-test-2026","content":$content,
        "stop_reason":"$stop","stop_sequence":null,"usage":$usage}"""

    private val toolUse =
        message("""[{"type":"tool_use","id":"toolu_1","name":"weather","input":{"city":"Rome"}}]""", "tool_use")

    private fun event(type: String, data: String) = "event: $type\ndata: $data\n\n"

    private val start = event(
        "message_start",
        """{"type":"message_start","message":{"id":"msg_2","type":"message","role":"assistant","model":"claude-test-2026",
          "content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":1,"cache_read_input_tokens":5}}}"""
            .replace("\n", "")
    ) + event("content_block_start", """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""")

    private fun delta(text: String) = event(
        "content_block_delta",
        """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$text"}}""",
    )

    private val end = event("content_block_stop", """{"type":"content_block_stop","index":0}""") +
        event("message_delta", """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":4}}""") +
        event("message_stop", """{"type":"message_stop"}""")

    private val stream = start + delta("Hel") + delta("lo") + end

    private fun apiError(type: String = "invalid_request_error", message: String = "nope") =
        """{"type":"error","error":{"type":"$type","message":"$message"}}"""

    @Test
    fun `A01 plain call, sync and async`() {
        answer = { _, _ -> json(message()) }
        val original = raw()
        val client = wrapAnthropic(original)
        assertEquals("msg_1", client.messages().create(params()).id())
        val future = withConversation("conv-a", Supplier { client.async().messages().create(params()) })
        assertEquals("msg_1", future.get(5, TimeUnit.SECONDS).id())

        val (sync, async) = spans(2)
        assertEquals("chat claude-test", sync.name)
        assertEquals("anthropic", sync.string("gen_ai.provider.name"))
        assertEquals("claude-test-2026", sync.string("gen_ai.response.model"))
        assertEquals(listOf("end_turn"), sync.strings("gen_ai.response.finish_reasons"))
        assertNull(sync.string("gen_ai.input.messages"))
        assertNull(sync.string("gen_ai.system_instructions"))
        assertNull(sync.string("gen_ai.conversation.id"))
        assertEquals("conv-a", async.string("gen_ai.conversation.id"))

        exported.spans.clear()
        original.messages().create(params())
        spans(0)
    }

    @Test
    fun `A07 input tokens include cache reads and writes`() {
        answer = { _, _ -> json(message()) }
        client().messages().create(params())

        val span = span()
        assertEquals(100, span.long("gen_ai.usage.input_tokens"))
        assertEquals(7, span.long("gen_ai.usage.output_tokens"))
        assertEquals(60, span.long("gen_ai.usage.cache_read.input_tokens"))
        assertEquals(30, span.long("gen_ai.usage.cache_write.input_tokens"))
    }

    @Test
    fun `A07 usage iterations are all billed`() {
        val usage = """{"input_tokens":1,"output_tokens":1,"iterations":[
          {"type":"compaction","input_tokens":100,"output_tokens":20,"cache_read_input_tokens":5},
          {"type":"message","input_tokens":10,"output_tokens":2,"cache_creation_input_tokens":7}]}"""
        answer = { _, _ -> json(message(usage = usage)) }
        client().messages().create(params())

        val span = span()
        assertEquals(122, span.long("gen_ai.usage.input_tokens"))
        assertEquals(22, span.long("gen_ai.usage.output_tokens"))
    }

    @Test
    fun `A02 stream read to the end, sync, async and accumulated`() {
        answer = { _, _ -> sse(stream) }
        val client = client(AiOptions(captureContent = true))
        val accumulator = MessageAccumulator.create()
        client.messages().createStreaming(params()).use { it.stream().forEach(accumulator::accumulate) }
        assertEquals("Hello", accumulator.message().content()[0].asText().text())

        val async = client.async().messages().createStreaming(params())
        async.subscribe { }
        async.onCompleteFuture().get(5, TimeUnit.SECONDS)

        spans(2).forEach {
            assertEquals(15, it.long("gen_ai.usage.input_tokens"))
            assertEquals(4, it.long("gen_ai.usage.output_tokens"))
            assertEquals(listOf("end_turn"), it.strings("gen_ai.response.finish_reasons"))
            assertTrue("Hello" in it.string("gen_ai.output.messages")!!)
        }
    }

    private fun slow(): MockResponse {
        val body = start + delta("first") + delta("x ".repeat(50)).repeat(400) + end
        return sse(body).setChunkedBody(body, 4096).throttleBody(8192, 100, TimeUnit.MILLISECONDS)
    }

    @Test
    fun `A03 stream abandoned keeps what was received and no placeholder`() {
        answer = { _, _ -> slow() }
        client(AiOptions(captureContent = true)).messages().createStreaming(params()).use {
            it.stream().limit(3).count()
        }
        val span = span()
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        assertEquals(15, span.long("gen_ai.usage.input_tokens"))
        assertNull(span.long("gen_ai.usage.output_tokens"))
        assertTrue("first" in span.string("gen_ai.output.messages")!!)
    }

    @Test
    fun `A03 async stream closed early, before and after the first byte`() {
        answer = { _, _ -> sse(stream).setHeadersDelay(2, TimeUnit.SECONDS) }
        val async = client().async()
        val early = async.messages().createStreaming(params())
        early.subscribe { }
        Thread.sleep(500)
        early.close()

        answer = { _, _ -> slow() }
        val late = async.messages().createStreaming(params())
        late.subscribe { }
        Thread.sleep(700)
        late.close()

        spans(2).forEach {
            assertNull(it.string("error.type"))
            assertEquals(StatusCode.UNSET, it.status.statusCode)
        }
    }

    @Test
    fun `aborting a call that does not stream is an error`() {
        answer = { _, _ -> json(message()).setHeadersDelay(2, TimeUnit.SECONDS) }
        val future = client().async().messages().create(params())
        Thread.sleep(500)
        future.cancel(true)

        val span = span()
        assertEquals("CancellationException", span.string("error.type"))
        assertEquals(StatusCode.ERROR, span.status.statusCode)
    }

    @Test
    fun `A04 stream that fails midway, by the connection and by an error event`() {
        answer = { _, _ -> sse(stream).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
        assertFailsWith<AnthropicIoException> {
            client().messages().createStreaming(params()).use { it.stream().count() }
        }
        answer = { _, _ -> sse(start + event("error", apiError("overloaded_error", "MARKER"))) }
        assertFailsWith<SseException> {
            client().messages().createStreaming(params()).use { it.stream().count() }
        }

        val (connection, errorEvent) = spans(2)
        assertEquals("AnthropicIoException", connection.string("error.type"))
        assertEquals("overloaded_error", errorEvent.string("error.type"))
        assertEquals(StatusCode.ERROR, errorEvent.status.statusCode)
        assertFalse(errorEvent.dump().contains("MARKER"))
    }

    @Test
    fun `A05 the same provider error reaches the caller`() {
        answer = { _, _ -> json(apiError(), 400) }
        val plain = assertFailsWith<BadRequestException> { raw().messages().create(params()) }
        val wrapped = assertFailsWith<BadRequestException> { client().messages().create(params()) }
        assertEquals(plain.message, wrapped.message)
        val async = assertFailsWith<CompletionException> { client().async().messages().create(params()).join() }
        assertTrue(async.cause is BadRequestException)

        spans(2).forEach {
            assertEquals("BadRequestException", it.string("error.type"))
            assertEquals(400, it.long("http.response.status_code"))
        }
    }

    @Test
    fun `retries are one span per attempt`() {
        var attempts = 0
        answer = { _, _ ->
            if (attempts++ == 0) json(apiError(), 529).setHeader("retry-after-ms", "1") else json(message())
        }
        wrapAnthropic(raw(retries = 2)).messages().create(params())

        val (first, second) = spans(2)
        assertEquals("InternalServerException", first.string("error.type"))
        assertNull(first.long("gen_ai.usage.input_tokens"))
        assertEquals(1, second.long("http.request.resend_count"))
        assertEquals(100, second.long("gen_ai.usage.input_tokens"))
    }

    @Test
    fun `A06 tool calls and A09 content on`() {
        answer = { _, _ -> json(toolUse) }
        client(AiOptions(captureContent = true)).messages().create(params("what is the weather"))

        val span = span()
        assertEquals(listOf("tool_use"), span.strings("gen_ai.response.finish_reasons"))
        assertEquals(
            """[{"role":"user","parts":[{"type":"text","content":"what is the weather"}]}]""",
            span.string("gen_ai.input.messages"),
        )
        assertEquals("""[{"type":"text","content":"be brief"}]""", span.string("gen_ai.system_instructions"))
        assertEquals(
            """[{"role":"assistant","parts":[{"type":"tool_call","id":"toolu_1","name":"weather","arguments":{"city":"Rome"}}],"finish_reason":"tool_use"}]""",
            span.string("gen_ai.output.messages"),
        )
    }

    @Test
    fun `A09 images and documents, also inside tool results`() {
        answer = { _, _ -> json(message()) }
        val body = """{"role":"user","content":[
          {"type":"image","source":{"type":"base64","media_type":"image/png","data":"${"QUJD".repeat(10)}"}},
          {"type":"tool_result","tool_use_id":"t","content":[
            {"type":"document","source":{"type":"url","url":"https://example.com/SECRET.pdf"}}]}]}"""
        val params = MessageCreateParams.builder().model(Model.of("claude-test")).maxTokens(1)
            .addMessage(com.anthropic.core.jsonMapper().readValue(body, com.anthropic.models.messages.MessageParam::class.java))
            .build()
        client(AiOptions(captureContent = true)).messages().create(params)

        val input = span().string("gen_ai.input.messages")!!
        assertTrue("""{"type":"blob","modality":"image","mime_type":"image/png","size":30}""" in input, input)
        assertTrue("""{"type":"uri","modality":"document"}""" in input, input)
        assertFalse("SECRET" in input)
        assertFalse("QUJD" in input)
    }

    @Test
    fun `A10 conversation id across concurrent calls`() {
        answer = { _, _ -> json(message()).setHeadersDelay(50, TimeUnit.MILLISECONDS) }
        val client = client()
        val threads = (1..5).map { n ->
            Thread {
                withConversation("c$n") {
                    client.async().messages().create(params()).join()
                    client.messages().create(params())
                }
            }.apply { start() }
        }
        threads.forEach { it.join() }

        val spans = spans(10)
        (1..5).forEach { n -> assertEquals(2, spans.count { it.string("gen_ai.conversation.id") == "c$n" }) }
    }

    @Test
    fun `A11 without an initialised SDK nothing is recorded`() {
        answer = { _, _ -> json(message()) }
        val client = client()
        ActiveTraceContext.reset()
        assertEquals("msg_1", client.messages().create(params()).id())
        spans(0)
    }

    @Test
    fun `the spans of the client itself are turned off, so a call counts once`() {
        answer = { _, _ -> json(message()) }
        val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exported)).build()
        GlobalOpenTelemetry.resetForTest()
        OpenTelemetrySdk.builder().setTracerProvider(provider).buildAndRegisterGlobal()
        try {
            raw().messages().create(params())
            assertTrue(span().instrumentationScopeInfo.name.startsWith("com.anthropic"), "the client has its own spans")

            exported.spans.clear()
            client().messages().create(params())
            assertEquals("logtide-kotlin", span().instrumentationScopeInfo.name)
        } finally {
            GlobalOpenTelemetry.resetForTest()
        }
    }

    private fun weather(run: (String) -> String) = BetaRunnableTool.of(
        BetaTool.builder().name("weather").inputSchema(BetaTool.InputSchema.builder().build()).build()
    ) { input -> BetaToolResultBlockParam.Content.ofString(run(input)) }

    private fun runnerParams() = BetaParams.builder().model("claude-test").maxTokens(100)
        .addUserMessage("weather?").addTool(weather { "sunny" }).build()

    private fun toolThenAnswer() {
        var turn = 0
        answer = { _, _ -> if (turn++ % 2 == 0) json(toolUse) else json(message()) }
    }

    private fun toolStream(): String = start.substringBefore("event: content_block_start") +
        event(
            "content_block_start",
            """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"weather","input":{}}}""",
        ) +
        event("content_block_delta", """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{}"}}""") +
        end.replace("end_turn", "tool_use")

    @Test
    fun `A15 tool runner iterated outside the conversation it was created in`() {
        toolThenAnswer()
        val runner = withConversation("conv-r", Supplier { client().beta().messages().toolRunner(runnerParams()) })
        assertEquals(2, runner.count())

        spans(2).forEach { assertEquals("conv-r", it.string("gen_ai.conversation.id")) }
    }

    @Test
    fun `A15 tool runner streaming, and failing`() {
        var turn = 0
        answer = { _, _ -> if (turn++ == 0) sse(toolStream()) else sse(stream) }
        val runner = withConversation("conv-s", Supplier { client().beta().messages().toolRunner(runnerParams()) })
        runner.streaming().forEach { response -> response.stream().count() }
        spans(2).forEach {
            assertEquals("conv-s", it.string("gen_ai.conversation.id"))
            assertEquals(15, it.long("gen_ai.usage.input_tokens"))
        }

        exported.spans.clear()
        answer = { _, _ -> json(apiError(), 400) }
        val failing = withConversation("conv-f", Supplier { client().beta().messages().toolRunner(runnerParams()) })
        assertFailsWith<BadRequestException> { failing.toList() }
        val span = span()
        assertEquals("BadRequestException", span.string("error.type"))
        assertEquals("conv-f", span.string("gen_ai.conversation.id"))
    }

    private fun threadParams() =
        ThreadCreateParams.builder().model("claude-test").maxTokens(100).build()

    @Test
    fun `A15 thread, plain and streaming, keeps the conversation and parent of its creation`() {
        var streaming = false
        answer = { _, _ -> if (streaming) sse(stream) else json(message()) }
        val scope = dev.logtide.sdk.Scope().apply { setTraceContext("d".repeat(32), "4".repeat(16)) }
        val previous = dev.logtide.sdk.ScopeContext.activate(scope)
        val conversation = openConversation("conv-t")
        val thread = try {
            client().beta().messages().thread(threadParams())
        } finally {
            dev.logtide.sdk.ScopeContext.restore(previous)
        }
        dev.logtide.sdk.ScopeContext.activate(scope)
        thread.send("one")
        streaming = true
        thread.sendStreaming("two").use { it.stream().count() }
        dev.logtide.sdk.ScopeContext.restore(previous)

        spans(2).forEach {
            assertEquals("conv-t", it.string("gen_ai.conversation.id"))
            assertEquals("d".repeat(32), it.traceId)
        }

        exported.spans.clear()
        streaming = false
        answer = { _, _ -> json(apiError(), 400) }
        assertFailsWith<BadRequestException> { thread.send("three") }
        assertEquals("conv-t", span().string("gen_ai.conversation.id"))
        conversation.close()
    }

    @Test
    fun `A15 async thread`() {
        var streaming = false
        answer = { _, _ -> if (streaming) sse(stream) else json(message()) }
        val async = client().async()
        val conversation = openConversation("conv-at")
        val thread = async.beta().messages().thread(threadParams())
        thread.send("one").get(5, TimeUnit.SECONDS)
        streaming = true
        val response = thread.sendStreaming("two")
        response.subscribe { }
        response.onCompleteFuture().get(5, TimeUnit.SECONDS)
        streaming = false
        answer = { _, _ -> json(apiError(), 400) }
        assertFailsWith<Exception> { thread.send("three").get(5, TimeUnit.SECONDS) }

        spans(3).forEach { assertEquals("conv-at", it.string("gen_ai.conversation.id")) }
        conversation.close()
    }

    @Test
    fun `A15 helpers of the thread and raw response`() {
        toolThenAnswer()
        val conversation = openConversation("conv-tr")
        val thread = client().beta().messages().thread(
            ThreadCreateParams.builder().model("claude-test").maxTokens(100)
                .addUserMessage("weather?").addTool(weather { "sunny" }).build()
        )
        assertEquals(2, thread.toolRunner().count())
        conversation.close()
        spans(2).forEach { assertEquals("conv-tr", it.string("gen_ai.conversation.id")) }

        exported.spans.clear()
        answer = { _, _ -> json(message()) }
        client().messages().withRawResponse().create(params()).parse()
        client().beta().messages().withRawResponse().create(betaParams()).use { it.parse() }
        spans(2).forEach { assertEquals(100, it.long("gen_ai.usage.input_tokens")) }
    }
}
