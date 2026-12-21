@file:JvmName("LogTideAnthropic")

package dev.logtide.sdk.ai

import com.anthropic.client.AnthropicClient
import com.anthropic.client.AnthropicClientAsync
import com.anthropic.core.ClientOptions
import com.anthropic.core.RequestOptions
import com.anthropic.core.http.Headers
import com.anthropic.core.http.HttpClient
import com.anthropic.core.http.HttpMethod
import com.anthropic.core.http.HttpRequest
import com.anthropic.core.http.HttpResponse
import com.anthropic.core.http.Interceptor
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CompletableFuture

/**
 * A client that behaves like [client] and records its model calls. The original
 * is not modified. Returns [client] itself if the recording cannot be installed.
 *
 * The client has OpenTelemetry spans of its own, on by default. With the SDK
 * initialised they are turned off on the returned client, so that a call is not
 * counted twice: initialise before wrapping.
 */
@JvmOverloads
fun wrapAnthropic(client: AnthropicClient, options: AiOptions = AiOptions()): AnthropicClient {
    val ownSpansOff = sdkReady()
    return wrap(client, AnthropicClient::class.java) { raw, captured ->
        (raw as AnthropicClient).withOptions { install(it, options, captured, ownSpansOff) }
    }
}

/** [wrapAnthropic] for the asynchronous client. */
@JvmOverloads
fun wrapAnthropic(client: AnthropicClientAsync, options: AiOptions = AiOptions()): AnthropicClientAsync {
    val ownSpansOff = sdkReady()
    return wrap(client, AnthropicClientAsync::class.java) { raw, captured ->
        (raw as AnthropicClientAsync).withOptions { install(it, options, captured, ownSpansOff) }
    }
}

private val anthropic = Provider("anthropic", ::anthropicEndpoint, "Anthropic")

private fun <T : Any> wrap(client: T, type: Class<T>, record: (Any, Captured?) -> Any): T {
    if (Wrapper.isWrapped(client)) return client
    val packages = listOf("com.anthropic.client.", "com.anthropic.services.")
    return try {
        type.cast(Wrapper(client, type, record, packages).build())
    } catch (e: Exception) {
        notInstalled("anthropic-java", e)
        client
    } catch (e: LinkageError) {
        notInstalled("anthropic-java", e)
        client
    }
}

private fun install(builder: ClientOptions.Builder, options: AiOptions, captured: Captured?, ownSpansOff: Boolean) {
    // older clients have no spans of their own
    if (ownSpansOff) safe { builder.openTelemetry(false) }
    val recorder = Recorder(anthropic, options, captured)
    builder.addInterceptor(Interceptor { next -> AnthropicTransport(next, recorder) })
}

private class AnthropicTransport(private val delegate: HttpClient, private val recorder: Recorder) : HttpClient {

    private fun begin(request: HttpRequest): Exchange? = attempt {
        recorder.begin(
            post = request.method == HttpMethod.POST,
            path = request.pathSegments,
            retries = { request.headers.values("X-Stainless-Retry-Count").firstOrNull()?.toIntOrNull() ?: 0 },
            body = {
                request.body().orElse(null)?.takeIf { it.repeatable() }?.let { body ->
                    ByteArrayOutputStream().also(body::writeTo).toByteArray()
                }
            },
        )
    }

    private fun observe(exchange: Exchange, response: HttpResponse): HttpResponse = attempt {
        exchange.response(response.statusCode(), response.headers().values("content-type").firstOrNull())
        AnthropicResponse(response, exchange)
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
        safe { onCancel(request) { exchange.cancelled() } }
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
     * Cancelling the future of an asynchronous call closes the response below
     * the interceptors. The signal has no public accessor.
     */
    private fun onCancel(request: HttpRequest, action: () -> Unit) {
        val signal = HttpRequest::class.java.getDeclaredField("cancellation")
            .apply { isAccessible = true }
            .get(request) as CompletableFuture<*>
        signal.thenRun { safe(action) }
    }
}

// no `by` delegation: the interface's own default methods must read the watched body
private class AnthropicResponse(private val response: HttpResponse, private val exchange: Exchange) : HttpResponse {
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
