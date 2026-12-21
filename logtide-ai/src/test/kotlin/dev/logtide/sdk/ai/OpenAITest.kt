package dev.logtide.sdk.ai

import com.openai.errors.BadRequestException
import com.openai.errors.OpenAIIoException
import com.openai.errors.SseException
import com.openai.helpers.ChatCompletionToolRunner
import com.openai.models.embeddings.EmbeddingCreateParams
import com.openai.models.responses.ResponseCreateParams
import dev.logtide.sdk.ActiveTraceContext
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import java.util.function.Supplier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenAITest : AiTest() {

    private fun client(options: AiOptions = AiOptions(), retries: Int = 0) =
        wrapOpenAI(openAI(url, retries), options)

    class Weather {
        @JvmField
        var city: String = ""
    }

    @Test
    fun `A01 plain call`() {
        answer = { _, _ -> json(completion()) }
        val original = openAI(url)
        val result = wrapOpenAI(original).chat().completions().create(chat())

        assertEquals("hi there", result.choicesOrThrow()[0].messageOrThrow().content().get())
        val span = span()
        assertEquals("chat gpt-test", span.name)
        assertEquals(SpanKind.CLIENT, span.kind)
        assertEquals("openai", span.string("gen_ai.provider.name"))
        assertEquals("gpt-test-2026", span.string("gen_ai.response.model"))
        assertEquals("chatcmpl-1", span.string("gen_ai.response.id"))
        assertEquals(listOf("stop"), span.strings("gen_ai.response.finish_reasons"))
        assertNull(span.string("gen_ai.input.messages"))

        exported.spans.clear()
        original.chat().completions().create(chat())
        spans(0) // the original client is not modified
    }

    @Test
    fun `A01 async call keeps conversation and parent`() {
        answer = { _, _ -> json(completion()) }
        val client = client().async()
        val parent = dev.logtide.sdk.Scope().apply { setTraceContext("c".repeat(32), "3".repeat(16)) }
        val previous = dev.logtide.sdk.ScopeContext.activate(parent)
        val future = try {
            withConversation("conv-1", Supplier { client.chat().completions().create(chat()) })
        } finally {
            dev.logtide.sdk.ScopeContext.restore(previous)
        }
        assertEquals("chatcmpl-1", future.get(5, TimeUnit.SECONDS).idOrThrow())

        val span = span()
        assertEquals("conv-1", span.string("gen_ai.conversation.id"))
        assertEquals("c".repeat(32), span.traceId)
        assertEquals("3".repeat(16), span.parentSpanId)
    }

    @Test
    fun `A01 an async client wrapped directly, and derived with withOptions`() {
        answer = { _, _ -> json(completion()) }
        val client = wrapOpenAI(openAI(url).async(), AiOptions(provider = "azure.ai.openai"))
        withConversation("conv-d", Supplier {
            client.withOptions { it.maxRetries(1) }.chat().completions().create(chat())
        }).get(5, TimeUnit.SECONDS)

        val span = span()
        assertEquals("azure.ai.openai", span.string("gen_ai.provider.name"))
        assertEquals("conv-d", span.string("gen_ai.conversation.id"))
    }

    @Test
    fun `wrapping twice records once`() {
        answer = { _, _ -> json(completion()) }
        wrapOpenAI(wrapOpenAI(openAI(url))).chat().completions().create(chat())
        span()
    }

    @Test
    fun `A02 stream read to the end`() {
        answer = { _, _ -> sse(chatStream) }
        val text = client(AiOptions(captureContent = true)).chat().completions().createStreaming(chat()).use { stream ->
            stream.stream().map { it.choicesOrThrow().firstOrNull()?.deltaOrThrow()?.content()?.orElse("") ?: "" }.toList().joinToString("")
        }
        assertEquals("Hello", text)

        val span = span()
        assertEquals(9, span.long("gen_ai.usage.input_tokens"))
        assertEquals(2, span.long("gen_ai.usage.output_tokens"))
        assertEquals(listOf("stop"), span.strings("gen_ai.response.finish_reasons"))
        assertTrue("Hello" in span.string("gen_ai.output.messages")!!)
        assertFalse(requests.single().contains("include_usage"), "options are not added")
    }

    @Test
    fun `A02 async stream`() {
        answer = { _, _ -> sse(chatStream) }
        var count = 0
        val stream = withConversation("conv-s", Supplier { client().async().chat().completions().createStreaming(chat()) })
        stream.subscribe { count++ }
        stream.onCompleteFuture().get(5, TimeUnit.SECONDS)

        assertEquals(5, count)
        assertEquals("conv-s", span().string("gen_ai.conversation.id"))
    }

    private fun slowStream() = sse(textChunk("first") + textChunk("x".repeat(100)).repeat(400) + lastChunks)
        .setChunkedBody(textChunk("first") + textChunk("x".repeat(100)).repeat(400) + lastChunks, 4096)
        .throttleBody(8192, 100, TimeUnit.MILLISECONDS)

    @Test
    fun `A03 stream abandoned`() {
        answer = { _, _ -> slowStream() }
        client(AiOptions(captureContent = true)).chat().completions().createStreaming(chat()).use { stream ->
            stream.stream().findFirst()
        }
        val span = span()
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        assertNull(span.string("error.type"))
        assertNull(span.long("gen_ai.usage.input_tokens"))
        assertTrue("first" in span.string("gen_ai.output.messages")!!)
    }

    @Test
    fun `A03 async stream closed before the first byte is not an error`() {
        answer = { _, _ -> sse(chatStream).setHeadersDelay(2, TimeUnit.SECONDS) }
        val stream = client().async().chat().completions().createStreaming(chat())
        stream.subscribe { }
        Thread.sleep(300)
        stream.close()

        val span = span()
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        assertNull(span.string("error.type"))
    }

    @Test
    fun `aborting a call that does not stream is an error`() {
        answer = { _, _ -> json(completion()) }
        val client = client().async()
        client.chat().completions().create(chat()).join()
        spans(1)
        exported.spans.clear()

        answer = { _, _ -> json(completion()).setHeadersDelay(1, TimeUnit.SECONDS) }
        val future: CompletableFuture<*> = client.chat().completions().create(chat())
        Thread.sleep(300)
        future.cancel(true)

        val span = span()
        assertEquals("CancellationException", span.string("error.type"))
        assertEquals(StatusCode.ERROR, span.status.statusCode)
    }

    @Test
    fun `A04 stream that fails midway`() {
        answer = { _, _ -> sse(chatStream).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
        assertFailsWith<OpenAIIoException> {
            client().chat().completions().createStreaming(chat()).use { it.stream().toList() }
        }
        val span = span()
        assertEquals("OpenAIIoException", span.string("error.type"))
        assertEquals(StatusCode.ERROR, span.status.statusCode)
    }

    @Test
    fun `A04 error event inside a stream`() {
        answer = { _, _ -> sse(textChunk("a") + "data: ${apiError("boom MARKER")}\n\n") }
        assertFailsWith<SseException> {
            client().chat().completions().createStreaming(chat()).use { it.stream().toList() }
        }
        val span = span()
        assertEquals("bad_thing", span.string("error.type"))
        assertFalse(span.dump().contains("MARKER"))
    }

    @Test
    fun `A05 the same provider error reaches the caller`() {
        answer = { _, _ -> json(apiError("nope"), 400) }
        val plain = assertFailsWith<BadRequestException> { openAI(url).chat().completions().create(chat()) }
        val wrapped = assertFailsWith<BadRequestException> { client().chat().completions().create(chat()) }
        assertEquals(plain.message, wrapped.message)

        val async = assertFailsWith<CompletionException> { client().async().chat().completions().create(chat()).join() }
        assertEquals(plain.message, async.cause!!.message)

        spans(2).forEach {
            assertEquals("BadRequestException", it.string("error.type"))
            assertEquals(400, it.long("http.response.status_code"))
            assertEquals(StatusCode.ERROR, it.status.statusCode)
        }
    }

    @Test
    fun `A05 connection refused`() {
        val client = client()
        server.shutdown()
        assertFailsWith<OpenAIIoException> { client.chat().completions().create(chat()) }
        assertEquals("OpenAIIoException", span().string("error.type"))
    }

    @Test
    fun `retries are one span per attempt and only the last carries tokens`() {
        var attempts = 0
        answer = { _, _ ->
            if (attempts++ == 0) json(apiError("later"), 500).setHeader("retry-after-ms", "1") else json(completion())
        }
        client(retries = 2).chat().completions().create(chat())

        val (first, second) = spans(2)
        assertEquals("InternalServerException", first.string("error.type"))
        assertNull(first.long("gen_ai.usage.input_tokens"))
        assertNull(first.long("http.request.resend_count"))
        assertEquals(1, second.long("http.request.resend_count"))
        assertEquals(100, second.long("gen_ai.usage.input_tokens"))
    }

    @Test
    fun `A06 tool calls`() {
        answer = { _, _ -> json(toolCallCompletion()) }
        client(AiOptions(captureContent = true)).chat().completions().create(chat())

        val span = span()
        assertEquals(listOf("tool_calls"), span.strings("gen_ai.response.finish_reasons"))
        assertTrue(
            """{"type":"tool_call","id":"call_1","name":"Weather","arguments":{"city":"Rome"}}""" in
                span.string("gen_ai.output.messages")!!
        )
    }

    @Test
    fun `A07 cached tokens are already in the input tokens`() {
        answer = { _, _ -> json(completion()) }
        client().chat().completions().create(chat())

        val span = span()
        assertEquals(100, span.long("gen_ai.usage.input_tokens"))
        assertEquals(60, span.long("gen_ai.usage.cache_read.input_tokens"))
        assertNull(span.long("gen_ai.usage.cache_write.input_tokens"))
    }

    @Test
    fun `A10 conversation id across concurrent calls`() {
        answer = { _, _ -> json(completion()).setHeadersDelay(50, TimeUnit.MILLISECONDS) }
        val async = client().async()
        val sync = client()
        val threads = (1..5).map { n ->
            Thread {
                withConversation("c$n") {
                    async.chat().completions().create(chat("c$n")).join()
                    sync.chat().completions().create(chat("c$n"))
                }
            }.apply { start() }
        }
        threads.forEach { it.join() }

        val spans = spans(10)
        (1..5).forEach { n -> assertEquals(2, spans.count { it.string("gen_ai.conversation.id") == "c$n" }) }
    }

    @Test
    fun `A10 coroutines around the asynchronous client`() = runBlocking {
        answer = { _, _ -> json(completion()).setHeadersDelay(50, TimeUnit.MILLISECONDS) }
        val client = client().async()
        (1..5).map { n ->
            async(Dispatchers.Default) {
                withConversationSuspend("k$n") {
                    delay(10)
                    client.chat().completions().create(chat("k$n")).await()
                    withContext(Dispatchers.IO) { client.chat().completions().create(chat("k$n")).await() }
                }
            }
        }.awaitAll()

        val spans = spans(10)
        (1..5).forEach { n -> assertEquals(2, spans.count { it.string("gen_ai.conversation.id") == "k$n" }) }
    }

    @Test
    fun `usage and model of a response too long to keep whole`() {
        val vector = List(200_000) { "0.123456789012345" }.joinToString(",")
        answer = { _, _ ->
            json(
                """{"object":"list","data":[{"object":"embedding","index":0,"embedding":[$vector]},
                   {"object":"embedding","index":1,"embedding":[$vector]}],
                   "model":"text-embedding-test","usage":{"prompt_tokens":8000,"total_tokens":8000}}"""
            )
        }
        val params = EmbeddingCreateParams.builder().model("text-embedding-test").input("x").build()
        assertEquals(2, client().embeddings().create(params).dataOrThrow().size)

        val span = span()
        assertEquals("text-embedding-test", span.string("gen_ai.response.model"))
        assertEquals(8000, span.long("gen_ai.usage.input_tokens"))
    }

    @Test
    fun `conversation id of the option and of the request`() {
        answer = { _, _ -> json(response()) }
        val params = ResponseCreateParams.builder().model("gpt-test").input("hi").conversation("conv_req").build()
        client().responses().create(params)
        client(AiOptions(conversationId = "from-option")).responses().create(params)
        withConversation("from-context") { client(AiOptions(conversationId = "from-option")).responses().create(params) }

        assertEquals(
            listOf("conv_req", "from-option", "from-context"),
            spans(3).map { it.string("gen_ai.conversation.id") },
        )
    }

    @Test
    fun `A11 without an initialised SDK nothing is recorded`() {
        answer = { _, _ -> json(completion()) }
        val client = client()
        ActiveTraceContext.reset()
        assertEquals("chatcmpl-1", client.chat().completions().create(chat()).idOrThrow())
        client.async().chat().completions().create(chat()).join()
        spans(0)
    }

    @Test
    fun `A13 embeddings never record the input`() {
        answer = { _, _ ->
            json(
                """{"object":"list","model":"text-embedding-test",
                   "data":[{"object":"embedding","index":0,"embedding":[0.1,0.2]}],
                   "usage":{"prompt_tokens":3,"total_tokens":3}}"""
            )
        }
        val params = EmbeddingCreateParams.builder().model("text-embedding-test").input("MARKER").build()
        client(AiOptions(captureContent = true)).embeddings().create(params)

        val span = span()
        assertEquals("embeddings text-embedding-test", span.name)
        assertEquals(3, span.long("gen_ai.usage.input_tokens"))
        assertNull(span.long("gen_ai.usage.output_tokens"))
        assertFalse(span.dump().contains("MARKER"))
    }

    private fun response(status: String = "completed", extra: String = "") = """
        {"id":"resp_1","object":"response","created_at":1,"model":"gpt-test-2026","status":"$status",
         "output":[{"type":"message","id":"msg_1","role":"assistant","status":"completed",
           "content":[{"type":"output_text","text":"done","annotations":[]}]}],
         "parallel_tool_calls":true,"tool_choice":"auto","tools":[]$extra,
         "usage":{"input_tokens":30,"output_tokens":4,"total_tokens":34,
           "input_tokens_details":{"cached_tokens":10},"output_tokens_details":{"reasoning_tokens":0}}}
    """.trimIndent()

    private fun responseParams() = ResponseCreateParams.builder().model("gpt-test").instructions("be brief").input("hi").build()

    @Test
    fun `responses API, plain and streamed`() {
        val events = """
            event: response.created
            data: {"type":"response.created","sequence_number":0,"response":{"id":"resp_2","model":"gpt-test-2026","status":"in_progress","output":[]}}

            event: response.output_item.added
            data: {"type":"response.output_item.added","sequence_number":1,"output_index":0,"item":{"type":"message","id":"m","role":"assistant","status":"in_progress","content":[]}}

            event: response.output_text.delta
            data: {"type":"response.output_text.delta","sequence_number":2,"output_index":0,"content_index":0,"item_id":"m","delta":"str","logprobs":[]}

            event: response.completed
            data: {"type":"response.completed","sequence_number":3,"response":{"id":"resp_2","model":"gpt-test-2026","status":"completed","output":[],"usage":{"input_tokens":5,"output_tokens":1,"total_tokens":6}}}


        """.trimIndent()
        answer = { _, body -> if ("\"stream\":true" in body) sse(events) else json(response()) }
        val client = client(AiOptions(captureContent = true))
        client.responses().create(responseParams())
        client.responses().createStreaming(responseParams()).use { it.stream().toList() }

        val (plain, streamed) = spans(2)
        assertEquals(30, plain.long("gen_ai.usage.input_tokens"))
        assertEquals(10, plain.long("gen_ai.usage.cache_read.input_tokens"))
        assertEquals(listOf("completed"), plain.strings("gen_ai.response.finish_reasons"))
        assertTrue("be brief" in plain.string("gen_ai.system_instructions")!!)
        assertTrue("done" in plain.string("gen_ai.output.messages")!!)
        assertEquals(5, streamed.long("gen_ai.usage.input_tokens"))
        assertEquals("resp_2", streamed.string("gen_ai.response.id"))
        assertTrue("str" in streamed.string("gen_ai.output.messages")!!)
    }

    @Test
    fun `a failure inside a successful response`() {
        answer = { _, _ ->
            json(response("failed", ""","error":{"code":"server_error","message":"MARKER"}"""))
        }
        client().responses().create(responseParams())

        val span = span()
        assertEquals("server_error", span.string("error.type"))
        assertEquals(StatusCode.ERROR, span.status.statusCode)
        assertFalse(span.dump().contains("MARKER"))
    }

    @Test
    fun `A15 tool runner, with success, error and conversation`() {
        var turn = 0
        answer = { _, _ -> if (turn++ == 0) json(toolCallCompletion()) else json(completion()) }
        val runner = ChatCompletionToolRunner.builder()
            .client(client())
            .addTool(Weather::class.java) { "sunny in " + it.city }
            .build()
        withConversation("conv-r") { runner.run(chat()) }
        spans(2).forEach { assertEquals("conv-r", it.string("gen_ai.conversation.id")) }

        exported.spans.clear()
        answer = { _, _ -> json(apiError("no"), 400) }
        assertFailsWith<ChatCompletionToolRunner.RunException> { withConversation("conv-r") { runner.run(chat()) } }
        assertEquals("BadRequestException", span().string("error.type"))
    }

    @Test
    fun `A15 raw response and structured output are recorded once`() {
        answer = { _, _ -> json(completion("""{\"city\":\"Rome\"}""")) }
        val client = client()
        client.withRawResponse().chat().completions().create(chat()).parse()
        client.chat().completions().create(chat().toBuilder().responseFormat(Weather::class.java).build())
        client.async().withRawResponse().chat().completions().create(chat()).join().use { it.parse() }
        spans(3).forEach { assertEquals(100, it.long("gen_ai.usage.input_tokens")) }
    }

    @Test
    fun `a raw response the caller does not read is not read`() {
        answer = { _, _ -> json(completion()) }
        client().withRawResponse().chat().completions().create(chat()).use { assertEquals(200, it.statusCode()) }
        assertNull(span().long("gen_ai.usage.input_tokens"))
    }

    @Test
    fun `A15 raw stream`() {
        answer = { _, _ -> sse(chatStream) }
        client().withRawResponse().chat().completions().createStreaming(chat()).use { raw ->
            raw.parse().use { it.stream().toList() }
        }
        assertEquals(9, span().long("gen_ai.usage.input_tokens"))
    }
}
