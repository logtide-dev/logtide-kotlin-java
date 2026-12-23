package dev.logtide.sdk.ai

import dev.logtide.sdk.testing.logtideServer
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.Model
import dev.logtide.sdk.ActiveTraceContext
import dev.logtide.sdk.otel.LogTideOpenTelemetry
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.SpanProcessor
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.net.URL
import java.net.URLClassLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SafetyTest : AiTest() {

    private fun anthropicParams(prompt: String) = MessageCreateParams.builder()
        .model(Model.of("claude-test")).maxTokens(10).system("$prompt system").addUserMessage(prompt).build()

    private fun anthropicClient() =
        AnthropicOkHttpClient.builder().baseUrl(url).apiKey("test").maxRetries(0).build()

    @Test
    fun `A08 with content off the marker is nowhere in what is sent to LogTide`() {
        val marker = "MARKER-7f3a"
        val logtide = logtideServer()
        logtide.start()
        repeat(5) { logtide.enqueue(MockResponse()) }
        val provider = LogTideOpenTelemetry.create(
            apiUrl = logtide.url("/").toString(), apiKey = "lp_test", service = "test",
        )
        try {
            answer = { request, _ ->
                val anthropic = request.path!!.endsWith("/messages")
                json(
                    if (anthropic) {
                        """{"id":"msg","type":"message","role":"assistant","model":"claude-test",
                           "content":[{"type":"text","text":"$marker"},
                             {"type":"tool_use","id":"t","name":"f","input":{"q":"$marker"}}],
                           "stop_reason":"tool_use","usage":{"input_tokens":1,"output_tokens":1}}"""
                    } else {
                        toolCallCompletion("""{\"city\":\"$marker\"}""")
                    }
                )
            }
            val openai = wrapOpenAI(openAI(url))
            val anthropic = wrapAnthropic(anthropicClient())
            openai.chat().completions().create(chat(marker))
            anthropic.messages().create(anthropicParams(marker))
            answer = { _, _ -> json(apiError(marker), 400) }
            assertFailsWith<Exception> { openai.chat().completions().create(chat(marker)) }
            assertFailsWith<Exception> { anthropic.messages().create(anthropicParams(marker)) }
            startAiCall(AiCallInfo(operation = "execute_tool", toolName = "f", toolArguments = marker)).use {
                it.recordResponse(AiResponse(toolResult = marker))
                it.recordError(IllegalStateException(marker))
            }
            provider.forceFlush().join(10, java.util.concurrent.TimeUnit.SECONDS)

            assertTrue(logtide.requestCount > 0)
            val sent = (1..logtide.requestCount).joinToString { logtide.takeRequest().body.readUtf8() }
            assertTrue("claude-test" in sent && "execute_tool f" in sent, "the spans were exported")
            assertFalse(marker in sent)
        } finally {
            provider.close()
            logtide.shutdown()
        }
    }

    @Test
    fun `A05 with content on the error keeps its message and the span ends`() {
        answer = { _, _ -> json(apiError("quota MARKER"), 400) }
        val options = AiOptions(captureContent = true)
        val openai = wrapOpenAI(openAI(url), options)
        val anthropic = wrapAnthropic(anthropicClient(), options)
        assertFailsWith<Exception> { openai.chat().completions().create(chat()) }
        assertFailsWith<Exception> { openai.async().chat().completions().create(chat()).join() }
        assertFailsWith<Exception> { openai.chat().completions().createStreaming(chat()) }
        assertFailsWith<Exception> { anthropic.messages().create(anthropicParams("hi")) }
        assertFailsWith<Exception> { anthropic.async().messages().create(anthropicParams("hi")).join() }
        assertFailsWith<Exception> { anthropic.messages().createStreaming(anthropicParams("hi")) }

        spans(6).forEach {
            assertEquals("BadRequestException", it.string("error.type"))
            assertEquals("quota MARKER", it.status.description)
        }
    }

    @Test
    fun `aborting after the headers and before the body ends the span as an error`() {
        answer = { request, _ ->
            val body = if (request.path!!.endsWith("/messages")) {
                """{"id":"m","type":"message","role":"assistant","model":"c","content":[],"stop_reason":"end_turn",
                   "usage":{"input_tokens":1,"output_tokens":1}}"""
            } else {
                completion()
            }
            json(body).setBodyDelay(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        val openai = wrapOpenAI(openAI(url)).async()
        val anthropic = wrapAnthropic(anthropicClient()).async()
        val futures = listOf(
            openai.chat().completions().create(chat()),
            anthropic.messages().create(anthropicParams("hi")),
        )
        Thread.sleep(700)
        futures.forEach { it.cancel(true) }

        spans(2).forEach { assertEquals(io.opentelemetry.api.trace.StatusCode.ERROR, it.status.statusCode) }
    }

    private fun installFailing(onStart: Boolean, onEnd: Boolean) {
        val failing = object : SpanProcessor {
            override fun onStart(parentContext: Context, span: ReadWriteSpan) {
                if (onStart) error("start")
            }
            override fun isStartRequired() = true
            override fun onEnd(span: ReadableSpan) {
                if (onEnd) error("end")
            }
            override fun isEndRequired() = true
        }
        ActiveTraceContext.reset()
        LogTideOpenTelemetry.install(SdkTracerProvider.builder().addSpanProcessor(failing).build())
    }

    @Test
    fun `A12 a failure of the helper does not change the call`() {
        answer = { _, _ -> json(completion()) }
        for ((onStart, onEnd) in listOf(true to false, false to true)) {
            installFailing(onStart, onEnd)
            val client = wrapOpenAI(openAI(url), AiOptions(captureContent = true))
            assertEquals("chatcmpl-1", client.chat().completions().create(chat()).idOrThrow())
            assertEquals("chatcmpl-1", client.async().chat().completions().create(chat()).join().idOrThrow())
            answer = { _, _ -> sse(chatStream) }
            client.chat().completions().createStreaming(chat()).use { assertEquals(5, it.stream().count()) }
            answer = { _, _ -> json(completion()) }
            startAiCall(AiCallInfo(model = "m")).use { it.recordError(RuntimeException()) }
        }
    }

    @Test
    fun `A12 an answer the helper cannot read is left to the client`() {
        answer = { _, _ -> json("not json") }
        val plain = assertFailsWith<Exception> { openAI(url).chat().completions().create(chat()) }
        val wrapped = assertFailsWith<Exception> { wrapOpenAI(openAI(url)).chat().completions().create(chat()) }
        assertEquals(plain.javaClass, wrapped.javaClass)
        assertNotNull(span())
    }

    /** The SDK as an application without the provider clients sees it. */
    private fun loaderWithout(vararg hidden: String): URLClassLoader {
        val urls = System.getProperty("java.class.path").split(java.io.File.pathSeparator)
            .map { java.io.File(it).toURI().toURL() }
            .filterNot { url: URL -> hidden.any { it in url.path.substringAfterLast('/') } }
        return URLClassLoader(urls.toTypedArray(), ClassLoader.getPlatformClassLoader())
    }

    @Test
    fun `the SDK loads and records without the clients on the classpath`() {
        loaderWithout("openai-java", "anthropic-java").use { loader ->
            assertFailsWith<ClassNotFoundException> { loader.loadClass("com.openai.client.OpenAIClient") }
            assertFailsWith<ClassNotFoundException> { loader.loadClass("com.anthropic.client.AnthropicClient") }
            val program = loader.loadClass("dev.logtide.sdk.ai.WithoutClients")
            assertEquals(true, program.getMethod("run").invoke(null))
        }
    }

    @Test
    fun `one client can be used without the other on the classpath`() {
        loaderWithout("anthropic-java").use { loader ->
            loader.loadClass("dev.logtide.sdk.ai.LogTideOpenAI").declaredMethods
        }
        loaderWithout("openai-java").use { loader ->
            loader.loadClass("dev.logtide.sdk.ai.LogTideAnthropic").declaredMethods
        }
    }
}
