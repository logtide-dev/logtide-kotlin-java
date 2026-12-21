@file:JvmName("LogTideOpenAI")

package dev.logtide.sdk.ai

import com.openai.client.OpenAIClient
import com.openai.client.OpenAIClientAsync
import com.openai.core.ClientOptions
import com.openai.core.RequestOptions
import com.openai.core.http.Headers
import com.openai.core.http.HttpClient
import com.openai.core.http.HttpMethod
import com.openai.core.http.HttpRequest
import com.openai.core.http.HttpResponse
import com.openai.core.http.WebSocketClient
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CompletableFuture

/**
 * A client that behaves like [client] and records its model calls. The original
 * is not modified. Returns [client] itself if the recording cannot be installed.
 */
@JvmOverloads
fun wrapOpenAI(client: OpenAIClient, options: AiOptions = AiOptions()): OpenAIClient =
    wrap(client, OpenAIClient::class.java) { raw, captured ->
        (raw as OpenAIClient).withOptions { install(it, options, captured) }
    }

/** [wrapOpenAI] for the asynchronous client. */
@JvmOverloads
fun wrapOpenAI(client: OpenAIClientAsync, options: AiOptions = AiOptions()): OpenAIClientAsync =
    wrap(client, OpenAIClientAsync::class.java) { raw, captured ->
        (raw as OpenAIClientAsync).withOptions { install(it, options, captured) }
    }

private val openAi = Provider("openai", ::openAiEndpoint, "OpenAI")

private inline fun <reified T : Any> wrap(
    client: T,
    type: Class<T>,
    noinline record: (Any, Captured?) -> Any,
): T {
    if (Wrapper.isWrapped(client)) return client
    return try {
        type.cast(Wrapper(client, type, record, listOf("com.openai.client.", "com.openai.services.")).build())
    } catch (e: Exception) {
        notInstalled("openai-java", e)
        client
    } catch (e: LinkageError) {
        notInstalled("openai-java", e)
        client
    }
}

internal fun notInstalled(library: String, error: Throwable) {
    System.getLogger("dev.logtide.sdk.ai").log(
        System.Logger.Level.WARNING,
        "LogTide could not wrap this $library client (${error.javaClass.name}): its calls are not recorded",
    )
}

/** The transport of the client has no public accessor: it is read from the builder's field. */
private fun install(builder: ClientOptions.Builder, options: AiOptions, captured: Captured?) {
    val field = builder.javaClass.getDeclaredField("httpClient").apply { isAccessible = true }
    var transport = field.get(builder) as HttpClient
    // a client wrapped before and taken apart again is not recorded twice
    if (transport is OpenAiTransport) transport = transport.delegate
    val recorder = Recorder(openAi, options, captured)
    val recording = OpenAiTransport(transport, recorder)
    // set on the field: the setter would add an owner that closes the shared transport
    // older clients have no WebSocket interface: that must not stop the recording
    field.set(builder, attempt { sockets(recording, transport) } ?: recording)
}

private fun sockets(recording: HttpClient, transport: HttpClient): HttpClient? =
    if (transport is WebSocketClient) OpenAiSocketTransport(recording, transport) else null

private class OpenAiSocketTransport(http: HttpClient, sockets: WebSocketClient) :
    HttpClient by http, WebSocketClient by sockets

private class OpenAiTransport(val delegate: HttpClient, private val recorder: Recorder) : HttpClient {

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
        safe { exchange.aborted = cancellation(requestOptions) }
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

    /**
     * Cancelling the future of an asynchronous call does not reach the
     * transport: the client only notes it and drops the answer when it comes.
     * The note has no public accessor.
     */
    private fun cancellation(options: RequestOptions): () -> Boolean {
        val note = RequestOptions::class.java.getDeclaredField("retryCancellation")
            .apply { isAccessible = true }
            .get(options) ?: return { false }
        val cancelled = note.javaClass.getMethod("getCancelled").apply { isAccessible = true }
        return { attempt { cancelled.invoke(note) as? Boolean } == true }
    }
}

// no `by` delegation: the interface's own default methods must read the watched body
private class OpenAiResponse(private val response: HttpResponse, private val exchange: Exchange) : HttpResponse {
    private val watched: InputStream by lazy { exchange.watch(response.body()) }

    override fun statusCode(): Int = response.statusCode()

    override fun headers(): Headers = response.headers()

    override fun requestId() = response.requestId()

    override fun body(): InputStream = watched

    override fun close() {
        try {
            response.close()
        } finally {
            safe { exchange.finish() }
        }
    }
}
