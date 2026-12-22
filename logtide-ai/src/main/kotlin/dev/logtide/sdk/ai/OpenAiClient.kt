@file:JvmName("LogTideOpenAI")

package dev.logtide.sdk.ai

import com.openai.client.OpenAIClient
import com.openai.client.OpenAIClientAsync
import com.openai.core.ClientOptions
import com.openai.core.RequestOptions
import com.openai.core.http.AsyncStreamResponse
import com.openai.core.http.Headers
import com.openai.core.http.HttpClient
import com.openai.core.http.HttpMethod
import com.openai.core.http.HttpRequest
import com.openai.core.http.HttpResponse
import com.openai.core.http.WebSocketClient
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeoutException
import java.util.function.Consumer

/**
 * A client that behaves like [client] and records its model calls. The original
 * is not modified. Returns [client] itself if the recording cannot be installed.
 */
@JvmOverloads
fun wrapOpenAI(client: OpenAIClient, options: AiOptions = AiOptions()): OpenAIClient =
    wrapping("openai-java", client, OpenAIClient::class.java) { binding(options).sync(client) }

/** [wrapOpenAI] for the asynchronous client. */
@JvmOverloads
fun wrapOpenAI(client: OpenAIClientAsync, options: AiOptions = AiOptions()): OpenAIClientAsync =
    wrapping("openai-java", client, OpenAIClientAsync::class.java) {
        binding(options).async(client, OpenAIClientAsync::class.java)
    }

private val openAi = Provider("openai", ::openAiEndpoint, "OpenAI")

private fun binding(options: AiOptions) = Binding(
    library = "com.openai",
    install = { builder, source -> install(builder as ClientOptions.Builder, Recorder(openAi, options, source)) },
    view = { client, binding -> complete<OpenAIClient>(SyncOpenAI(client as OpenAIClient, binding), client) },
    watch = ::watchAbort,
)

private class SyncOpenAI(private val target: OpenAIClient, private val binding: Binding) :
    OpenAIClient by target, Wrapped {

    private val asyncView by lazy {
        binding.async(target.async(), OpenAIClientAsync::class.java) as OpenAIClientAsync
    }

    override fun async(): OpenAIClientAsync = asyncView

    override fun withOptions(modifier: Consumer<ClientOptions.Builder>): OpenAIClient =
        binding.sync(target.withOptions(modifier)) as OpenAIClient
}

/**
 * Cancelling the future of a call, or closing a stream that has not opened, does
 * not reach the transport: the client only drops the answer when it comes.
 */
private fun watchAbort(result: Any, abort: Abort): Any = when (result) {
    is CompletableFuture<*> -> result.also {
        it.whenComplete { _, error ->
            if (error is CancellationException || error is TimeoutException) abort.abort()
        }
    }
    is AsyncStreamResponse<*> -> {
        // completes when the stream is closed, and after one that was read to its end
        result.onCompleteFuture().whenComplete { _, _ -> abort.abort() }
        @Suppress("UNCHECKED_CAST")
        Closing(result as AsyncStreamResponse<Any>, abort)
    }
    else -> result
}

/** Marks the call as given up before the client starts closing, which can fail a read in progress. */
private class Closing<T>(private val target: AsyncStreamResponse<T>, private val abort: Abort) :
    AsyncStreamResponse<T> {

    override fun subscribe(handler: AsyncStreamResponse.Handler<T>): AsyncStreamResponse<T> =
        apply { target.subscribe(handler) }

    override fun subscribe(handler: AsyncStreamResponse.Handler<T>, executor: Executor): AsyncStreamResponse<T> =
        apply { target.subscribe(handler, executor) }

    override fun onCompleteFuture(): CompletableFuture<Void?> = target.onCompleteFuture()

    override fun close() {
        abort.closing()
        target.close()
    }
}

/** The transport of the client has no public accessor: it is read from the builder's field. */
private fun install(builder: ClientOptions.Builder, recorder: Recorder) {
    val field = builder.javaClass.getDeclaredField("httpClient").apply { isAccessible = true }
    var transport = field.get(builder) as HttpClient
    // a copy replaces the recorder it inherited: a request is recorded once
    while (true) transport = (transport as? Replaceable)?.original ?: break
    val recording = OpenAiTransport(transport, recorder)
    // set on the field: the setter would add an owner that closes the shared transport
    // older clients have no WebSocket interface: that must not stop the recording
    field.set(builder, attempt { sockets(recording, transport) } ?: recording)
}

private fun sockets(recording: HttpClient, transport: HttpClient): HttpClient? =
    if (transport is WebSocketClient) OpenAiSocketTransport(recording, transport, transport) else null

/** A transport of ours over the client's [original] one. */
private interface Replaceable {
    val original: HttpClient
}

private class OpenAiSocketTransport(
    http: HttpClient,
    override val original: HttpClient,
    sockets: WebSocketClient,
) : HttpClient by http, WebSocketClient by sockets, Replaceable

private class OpenAiTransport(private val delegate: HttpClient, private val recorder: Recorder) :
    HttpClient, Replaceable {

    override val original: HttpClient get() = delegate


    private fun begin(request: HttpRequest): Exchange? = attempt {
        recorder.begin(
            post = request.method == HttpMethod.POST,
            path = request.pathSegments,
            retries = { request.headers.values("X-Stainless-Retry-Count").firstOrNull()?.toIntOrNull() ?: 0 },
            body = {
                request.body?.takeIf { it.repeatable() }?.let { body ->
                    ByteArrayOutputStream().also(body::writeTo).toByteArray()
                }
            },
        )
    }

    private fun observe(exchange: Exchange, response: HttpResponse): HttpResponse = attempt {
        exchange.response(response.statusCode(), response.headers().values("content-type").firstOrNull())
        OpenAiResponse(response, exchange)
    } ?: response

    override fun execute(request: HttpRequest, requestOptions: RequestOptions): HttpResponse {
        val exchange = begin(request) ?: return delegate.execute(request, requestOptions)
        val response = try {
            delegate.execute(request, requestOptions)
        } catch (e: Throwable) {
            safe { exchange.failed(e) }
            throw e
        }
        return observe(exchange, response)
    }

    override fun executeAsync(request: HttpRequest, requestOptions: RequestOptions): CompletableFuture<HttpResponse> {
        val exchange = begin(request) ?: return delegate.executeAsync(request, requestOptions)
        val transport = try {
            delegate.executeAsync(request, requestOptions)
        } catch (e: Throwable) {
            safe { exchange.failed(e) }
            throw e
        }
        val result = object : CompletableFuture<HttpResponse>() {
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
                val cancelled = super.cancel(mayInterruptIfRunning)
                if (cancelled) {
                    safe { exchange.cancelled() }
                    transport.cancel(mayInterruptIfRunning)
                }
                return cancelled
            }
        }
        transport.whenComplete { response, error ->
            if (error != null) {
                safe { exchange.failed(error) }
                result.completeExceptionally(error)
            } else {
                val observed = observe(exchange, response)
                if (!result.complete(observed)) observed.close()
            }
        }
        return result
    }

    override fun close() = delegate.close()
}

// no `by` delegation: the interface's own default methods must read the watched body
private class OpenAiResponse(private val response: HttpResponse, private val exchange: Exchange) : HttpResponse {
    private val watched: InputStream by lazy { exchange.watch(response.body()) }

    override fun statusCode(): Int = response.statusCode()

    override fun headers(): Headers = response.headers()

    override fun requestId() = response.requestId()

    override fun body(): InputStream = watched

    override fun close() {
        exchange.closing()
        try {
            response.close()
        } finally {
            safe { exchange.finish() }
        }
    }
}
