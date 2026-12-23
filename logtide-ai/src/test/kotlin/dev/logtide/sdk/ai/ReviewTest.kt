package dev.logtide.sdk.ai

import dev.logtide.sdk.testing.logtideServer
import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.helpers.BetaRunnableTool
import com.anthropic.models.beta.messages.BetaTool
import com.anthropic.models.beta.messages.BetaToolResultBlockParam
import com.anthropic.models.beta.messages.ThreadCreateParams
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.Model
import com.fasterxml.jackson.databind.ObjectMapper
import com.openai.models.embeddings.EmbeddingCreateParams
import dev.logtide.sdk.otel.LogTideOpenTelemetry
import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.TimeUnit
import java.util.function.Consumer
import java.util.function.Supplier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.anthropic.models.beta.messages.MessageCreateParams as BetaParams

class ReviewTest : AiTest() {

    private fun anthropic(retries: Int = 0): AnthropicClient =
        AnthropicOkHttpClient.builder().baseUrl(url).apiKey("test").maxRetries(retries).build()

    private fun messageParams() =
        MessageCreateParams.builder().model(Model.of("claude-test")).maxTokens(10).addUserMessage("hi").build()

    private fun betaParams() = BetaParams.builder().model("claude-test").maxTokens(10).addUserMessage("hi").build()

    private val message = """{"id":"msg_1","type":"message","role":"assistant","model":"claude-test",
        "content":[{"type":"text","text":"hi"}],"stop_reason":"end_turn","stop_sequence":null,
        "usage":{"input_tokens":1,"output_tokens":1}}"""

    private val anthropicStart = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m\"," +
        "\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-test\",\"content\":[],\"stop_reason\":null," +
        "\"stop_sequence\":null,\"usage\":{\"input_tokens\":3,\"output_tokens\":1}}}\n\n"

    /** A stream whose first event arrives at once and the rest very slowly. */
    private fun stalling(first: String): MockResponse =
        sse(first).setChunkedBody(first + ": wait\n".repeat(2000), 64)
            .throttleBody((first.length + 80).toLong(), 1, TimeUnit.SECONDS)

    private fun assertAbandoned(count: Int) {
        spans(count).forEach {
            assertNull(it.string("error.type"))
            assertEquals(StatusCode.UNSET, it.status.statusCode)
        }
        exported.spans.clear()
    }

    @Test
    fun `A03 a stream closed while being read is abandoned, not failed`() {
        val openai = wrapOpenAI(openAI(url))
        val claude = wrapAnthropic(anthropic())
        repeat(3) {
            answer = { _, _ -> stalling(textChunk("a")) }
            val stream = openai.chat().completions().createStreaming(chat())
            val closer = Thread { Thread.sleep(300); stream.close() }.apply { start() }
            runCatching { stream.stream().count() }
            closer.join()
            assertAbandoned(1)

            val async = openai.async().chat().completions().createStreaming(chat())
            val first = java.util.concurrent.CountDownLatch(1)
            async.subscribe { first.countDown() }
            assertTrue(first.await(5, TimeUnit.SECONDS), "the stream started")
            Thread.sleep(100)
            async.close()
            assertAbandoned(1)

            answer = { _, _ -> stalling(anthropicStart) }
            val other = claude.messages().createStreaming(messageParams())
            val otherCloser = Thread { Thread.sleep(300); other.close() }.apply { start() }
            runCatching { other.stream().count() }
            otherCloser.join()
            assertAbandoned(1)
        }
    }

    private fun interrupted(call: () -> Unit): Throwable {
        var thrown: Throwable? = null
        val thread = Thread { thrown = runCatching(call).exceptionOrNull() }.apply { start() }
        Thread.sleep(1500)
        thread.interrupt()
        thread.join(10_000)
        return thrown!!
    }

    @Test
    fun `an interrupted call throws what it throws without the helper`() {
        answer = { _, _ -> json("""{"type":"error","error":{"type":"api_error","message":"x"}}""", 500).setHeader("retry-after", "8") }
        val raw = anthropic(retries = 2)
        val wrapped = wrapAnthropic(raw)
        val expected = interrupted { raw.beta().messages().create(betaParams()) }.javaClass
        assertEquals<Class<*>>(InterruptedException::class.java, expected)
        assertEquals(expected, interrupted { wrapped.beta().messages().create(betaParams()) }.javaClass)
        assertEquals(expected, interrupted { wrapped.messages().create(messageParams()) }.javaClass)
        dev.logtide.sdk.ActiveTraceContext.reset()
        assertEquals(expected, interrupted { wrapped.beta().messages().create(betaParams()) }.javaClass)
    }

    @Test
    fun `every lazy helper of the synchronous service is bound`() {
        val wrapped = wrapAnthropic(anthropic()).beta().messages()
        val service = com.anthropic.services.blocking.beta.MessageService::class.java
        val lazy = service.methods.filter { it.name == "toolRunner" || it.name == "thread" }
        assertTrue(lazy.size >= 8)
        lazy.forEach {
            val own = wrapped.javaClass.getMethod(it.name, *it.parameterTypes)
            assertEquals(wrapped.javaClass, own.declaringClass, "$it")
        }
    }

    @Test
    fun `the same service is returned each time`() {
        val openai = wrapOpenAI(openAI(url))
        assertEquals(openai.async(), openai.async())
        assertEquals(openai.async().chat().completions(), openai.async().chat().completions())
        val claude = wrapAnthropic(anthropic())
        assertEquals(claude.beta().messages(), claude.beta().messages())
        assertEquals(claude.async().beta(), claude.async().beta())
    }

    @Test
    fun `A16 closing the SDK ends an open stream with the time of its last byte`() {
        dev.logtide.sdk.ActiveTraceContext.reset()
        val provider = SdkTracerProvider.builder()
            .addSpanProcessor(LogTideOpenTelemetry.openSpansProcessor())
            .addSpanProcessor(SimpleSpanProcessor.create(exported))
            .build()
        LogTideOpenTelemetry.install(provider)
        answer = { _, _ -> stalling(textChunk("first")) }
        val stream = wrapOpenAI(openAI(url), AiOptions(captureContent = true)).chat().completions().createStreaming(chat())
        stream.stream().iterator().next()
        Thread.sleep(800)
        provider.close()

        val span = span()
        assertTrue("first" in span.string("gen_ai.output.messages")!!)
        assertTrue(span.endEpochNanos - span.startEpochNanos < 700_000_000, "ended at the last byte")
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        stream.close()
    }

    @Test
    @org.junit.jupiter.api.Timeout(90) // starts programs of its own
    fun `A16 an open stream is exported when the process ends`() {
        val logtide = logtideServer()
        logtide.start()
        repeat(5) { logtide.enqueue(MockResponse()) }
        answer = { _, _ -> stalling(textChunk("first")) }
        val java = java.io.File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"), "dev.logtide.sdk.ai.ExitWithOpenStream",
            url, logtide.url("/").toString(),
        ).inheritIO().start()
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS))
            val request = logtide.takeRequest(5, TimeUnit.SECONDS)
            assertTrue(request != null && "chat gpt-test" in request.body.readUtf8())
        } finally {
            process.destroyForcibly()
            logtide.shutdown()
        }
    }

    private fun weather() = BetaRunnableTool.of(
        BetaTool.builder().name("weather").inputSchema(BetaTool.InputSchema.builder().build()).build()
    ) { BetaToolResultBlockParam.Content.ofString("sunny") }

    private fun threadParams() = ThreadCreateParams.builder().model("claude-test").maxTokens(10).build()

    private fun conversations(count: Int): List<String?> =
        spans(count).map { it.string("gen_ai.conversation.id") }.also { exported.spans.clear() }

    @Test
    fun `a tool runner keeps even an empty context`() {
        answer = { _, _ -> json(message) }
        val runner = wrapAnthropic(anthropic()).beta().messages().toolRunner(
            BetaParams.builder().model("claude-test").maxTokens(10).addUserMessage("x").addTool(weather()).build()
        )
        withConversation("other-request", Supplier { runner.count() })
        assertEquals(listOf<String?>(null), conversations(1))
    }

    @Test
    fun `A17 a thread uses the context of each send, and the one of its creation only while open`() {
        answer = { _, _ -> json(message) }
        val client = wrapAnthropic(anthropic())
        val thread = withConversation("request-A", Supplier {
            client.beta().messages().thread(threadParams()).also { it.send("inside") }
        })
        assertEquals(listOf<String?>("request-A"), conversations(1))
        withConversation("request-B") { thread.send("in B") }
        thread.send("after A ended")
        assertEquals(listOf("request-B", null), conversations(2))

        val scoped = openConversation("still-open")
        val other = client.beta().messages().thread(threadParams())
        Thread { other.send("another thread, while open") }.apply { start(); join() }
        scoped.close()
        Thread { other.send("after") }.apply { start(); join() }
        assertEquals(listOf("still-open", null), conversations(2))
    }

    @Test
    fun `A17 an asynchronous thread and service use the context of each call`() {
        answer = { _, _ -> json(message) }
        val async = wrapAnthropic(anthropic()).async()
        val service = withConversation("request-A", Supplier { async.beta().messages() })
        val thread = withConversation("request-A", Supplier { service.thread(threadParams()) })
        withConversation("request-B", Supplier { thread.send("x") }).get(5, TimeUnit.SECONDS)
        thread.send("y").get(5, TimeUnit.SECONDS)
        withConversation("request-C", Supplier { service.create(betaParams()) }).get(5, TimeUnit.SECONDS)
        service.create(betaParams()).get(5, TimeUnit.SECONDS)
        assertEquals(listOf("request-B", null, "request-C", null), conversations(4))
    }

    @Test
    fun `A08 embedding input does not leak through a provider error`() {
        answer = { _, _ -> json(apiError("Invalid input: 'SECRET-INPUT is too long'"), 400) }
        val client = wrapOpenAI(openAI(url), AiOptions(captureContent = true))
        val params = EmbeddingCreateParams.builder().model("emb").input("SECRET-INPUT").build()
        assertFailsWith<Exception> { client.embeddings().create(params) }
        assertFailsWith<Exception> { client.async().embeddings().create(params).join() }
        spans(2).forEach {
            assertFalse("SECRET" in it.dump(), it.dump())
            assertEquals("BadRequestException", it.string("error.type"))
        }
        exported.spans.clear()
        startAiCall(AiCallInfo(operation = "embeddings", captureContent = true))
            .use { it.recordError(IllegalStateException("SECRET-INPUT")) }
        assertFalse("SECRET" in span().dump())
    }

    data class Shot(val imageUrl: String, val data: String)
    private class Opaque {
        override fun toString() = "SECRET-TOSTRING"
    }

    private fun tool(value: Any): Pair<String, String> {
        startAiCall(AiCallInfo(operation = "execute_tool", toolName = "t", toolArguments = value, captureContent = true))
            .use { it.recordResponse(AiResponse(toolResult = value)) }
        val span = span()
        exported.spans.clear()
        return span.string("gen_ai.tool.call.arguments")!! to span.string("gen_ai.tool.call.result")!!
    }

    @Test
    fun `tool values of any Java type become JSON`() {
        val plain = mapOf("city" to "Rome", "image_url" to "https://files.example/LINK")
        val values = listOf<Any>(
            ObjectMapper().readTree("""{"city":"Rome","image_url":"https://files.example/LINK"}"""),
            JsonValue.from(plain),
            com.openai.core.JsonValue.from(plain),
        )
        for (value in values) {
            val (arguments, result) = tool(value)
            assertTrue("\"city\":\"Rome\"" in arguments, "$value: $arguments")
            assertEquals("""{"city":"Rome"}""", result, value.javaClass.name)
        }
        for (value in listOf<Any>(JavaRecords.shot(), Shot("https://files.example/LINK", "QUJD".repeat(200)))) {
            val (arguments, result) = tool(value)
            assertFalse("LINK" in result, result)
            assertFalse("QUJDQUJD" in arguments + result, arguments)
        }
        val (arguments, result) = tool(Opaque())
        assertFalse("SECRET" in arguments + result)
        assertEquals("""{"type":"uri"}""", tool(java.net.URI("https://files.example/LINK")).second)
    }

    @Test
    fun `embedded resources of MCP results are reduced, typed or not`() {
        val (_, result) = tool(
            mapOf("contents" to listOf(
                mapOf("uri" to "file:///home/u/MCPURI.txt", "text" to "file body MCPTEXT"),
                mapOf("uri" to "file:///MCPURI2", "blob" to "QUJD", "mimeType" to "application/pdf"),
            ))
        )
        assertFalse("MCP" in result, result)
        assertTrue(""""size":17""" in result, result)
    }

    @Test
    fun `A18 an unusual value drops at most itself`() {
        answer = { _, _ ->
            json(
                """{"id":["x"],"object":"chat.completion","created":1,"model":{"a":1},
                   "choices":[{"index":0,"finish_reason":["stop"],"message":{"role":["assistant"],"content":"kept"}}],
                   "usage":{"prompt_tokens":"many","completion_tokens":2,"total_tokens":2}}"""
            )
        }
        wrapOpenAI(openAI(url), AiOptions(captureContent = true)).chat().completions().create(chat("asked"))
        val span = span()
        assertEquals(2, span.long("gen_ai.usage.output_tokens"))
        assertTrue("kept" in span.string("gen_ai.output.messages")!!)
        assertTrue("asked" in span.string("gen_ai.input.messages")!!)
        exported.spans.clear()

        val broken = object : Iterable<String> {
            override fun iterator(): Iterator<String> = error("no")
        }
        val (arguments, _) = tool(mapOf("a" to broken, "b" to "kept"))
        assertTrue("kept" in arguments)
    }

    @Test
    fun `an aborted asynchronous call ends when it is aborted`() {
        // short enough for the fake server to shut down, long enough to tell the abort from the answer
        answer = { _, _ -> json(completion()).setHeadersDelay(4, TimeUnit.SECONDS) }
        val async = wrapOpenAI(openAI(url)).async()
        val future = async.chat().completions().create(chat())
        Thread.sleep(500)
        future.cancel(true)
        val aborted = span()
        assertEquals("CancellationException", aborted.string("error.type"))
        assertTrue(aborted.endEpochNanos - aborted.startEpochNanos < 2_000_000_000, "ended at the abort")
        exported.spans.clear()

        val stream = async.chat().completions().createStreaming(chat())
        stream.subscribe { }
        Thread.sleep(500)
        stream.close()
        assertAbandoned(1)
    }

    private fun withNativeTelemetry(block: (SdkTracerProvider) -> Unit) {
        val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exported)).build()
        GlobalOpenTelemetry.resetForTest()
        OpenTelemetrySdk.builder().setTracerProvider(provider).buildAndRegisterGlobal()
        try {
            block(provider)
        } finally {
            GlobalOpenTelemetry.resetForTest()
        }
    }

    private fun scopes(count: Int): List<String> =
        spans(count).map { it.instrumentationScopeInfo.name }.sorted().also { exported.spans.clear() }

    @Test
    fun `the telemetry of the client is decided at each call, not at wrap time`() {
        answer = { _, _ -> json(message) }
        withNativeTelemetry { provider ->
            dev.logtide.sdk.ActiveTraceContext.reset()
            val client = wrapAnthropic(anthropic())
            val kept = wrapAnthropic(anthropic(), AiOptions(keepClientTelemetry = true))
            client.messages().create(messageParams())
            assertEquals(listOf("com.anthropic.sdk.java"), scopes(1))

            LogTideOpenTelemetry.install(provider)
            client.messages().create(messageParams())
            assertEquals(listOf("logtide-kotlin"), scopes(1))
            client.beta().messages().create(betaParams())
            client.async().messages().create(messageParams()).get(5, TimeUnit.SECONDS)
            assertEquals(listOf("logtide-kotlin", "logtide-kotlin"), scopes(2))
            kept.messages().create(messageParams())
            assertEquals(listOf("com.anthropic.sdk.java", "logtide-kotlin"), scopes(2))
        }
    }

    @Test
    fun `a withOptions modifier is applied once`() {
        answer = { _, _ -> json(message) }
        var applied = 0
        val count = Consumer<com.anthropic.core.ClientOptions.Builder> { applied++ }
        val client = wrapAnthropic(anthropic()).async().beta().messages().withOptions(count)
        assertEquals(1, applied)
        withConversation("c", Supplier { client.create(betaParams()) }).get(5, TimeUnit.SECONDS)
        withConversation("c", Supplier { client.thread(threadParams()) }).send("x").get(5, TimeUnit.SECONDS)
        assertEquals(1, applied)
        assertEquals(listOf("c", null), conversations(2))
    }

    @Test
    fun `id and finish reason of a response too long to keep whole`() {
        val long = "x".repeat(5 * 1024 * 1024)
        answer = { request, _ ->
            json(
                if (request.path!!.endsWith("/messages")) message.replace("\"text\":\"hi\"", "\"text\":\"$long\"")
                else completion(long)
            )
        }
        wrapOpenAI(openAI(url)).chat().completions().create(chat())
        wrapAnthropic(anthropic()).messages().create(messageParams())
        val (openai, claude) = spans(2)
        assertEquals("chatcmpl-1", openai.string("gen_ai.response.id"))
        assertEquals(listOf("stop"), openai.strings("gen_ai.response.finish_reasons"))
        assertEquals("msg_1", claude.string("gen_ai.response.id"))
        assertEquals(listOf("end_turn"), claude.strings("gen_ai.response.finish_reasons"))
    }
}
