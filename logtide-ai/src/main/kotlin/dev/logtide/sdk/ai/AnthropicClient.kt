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
import com.anthropic.core.opentelemetry.OpenTelemetryOptions
import com.anthropic.helpers.BetaMessageThread
import com.anthropic.helpers.BetaToolRunner
import com.anthropic.helpers.StructuredBetaMessageThread
import com.anthropic.models.beta.messages.MessageCreateParams
import com.anthropic.models.beta.messages.StructuredThreadCreateParams
import com.anthropic.models.beta.messages.ThreadCreateParams
import com.anthropic.models.beta.messages.ToolRunnerCreateParams
import com.anthropic.services.blocking.BetaService
import com.anthropic.services.blocking.beta.MessageService
import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.api.trace.TracerProvider
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.function.Consumer

/**
 * A client that behaves like [client] and records its model calls. The original
 * is not modified. Returns [client] itself if the recording cannot be installed.
 *
 * The client has OpenTelemetry spans of its own, on by default. On the returned
 * client they are silent while the SDK is initialised, so that a call is not
 * counted twice; see [AiOptions.keepClientTelemetry].
 */
@JvmOverloads
fun wrapAnthropic(client: AnthropicClient, options: AiOptions = AiOptions()): AnthropicClient =
    wrapping("anthropic-java", client, AnthropicClient::class.java) { binding(options).sync(client) }

/** [wrapAnthropic] for the asynchronous client. */
@JvmOverloads
fun wrapAnthropic(client: AnthropicClientAsync, options: AiOptions = AiOptions()): AnthropicClientAsync =
    wrapping("anthropic-java", client, AnthropicClientAsync::class.java) {
        binding(options).async(client, AnthropicClientAsync::class.java)
    }

private val anthropic = Provider("anthropic", ::anthropicEndpoint, "Anthropic")

private fun binding(options: AiOptions) = Binding(
    library = "com.anthropic",
    install = { builder, source -> install(builder as ClientOptions.Builder, options, source) },
    view = { client, binding ->
        complete<AnthropicClient>(SyncAnthropic(client as AnthropicClient, binding), client)
    },
)

private fun install(builder: ClientOptions.Builder, options: AiOptions, source: Source) {
    // older clients have no spans of their own
    if (!options.keepClientTelemetry) safe { silenceOwnSpans(builder) }
    // a thread sends from the thread that asks it to, but the request leaves from the executor
    if (source is Source.AtEachSend) safe { carryToExecutor(builder) }
    val tap = Tap(Recorder(anthropic, options, source))
    // one recorder per client: a copy replaces the one it inherited
    safe {
        @Suppress("UNCHECKED_CAST")
        (field(builder, "interceptors") as MutableList<Interceptor>).removeAll { it is Tap }
    }
    builder.addInterceptor(tap)
}

private fun field(builder: ClientOptions.Builder, name: String): Any? =
    builder.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(builder)

private class Tap(private val recorder: Recorder) : Interceptor {
    override fun intercept(httpClient: HttpClient): HttpClient =
        // if an older recorder could not be removed, only the newest one records
        if (httpClient is AnthropicTransport) httpClient else AnthropicTransport(httpClient, recorder)
}

/**
 * Whether the SDK is initialised is asked at each span, not when the client is
 * wrapped: until then the client's spans go where they would have gone.
 */
private fun silenceOwnSpans(builder: ClientOptions.Builder) {
    try {
        val current = field(builder, "openTelemetry") as OpenTelemetryOptions
        val own = current.tracerProvider().orElse(null)
        if (own !is UnlessRecording) {
            builder.openTelemetry(current.toBuilder().tracerProvider(UnlessRecording(own)).build())
        }
    } catch (e: ReflectiveOperationException) {
        if (sdkReady()) builder.openTelemetry(false)
    }
}

private class UnlessRecording(private val own: TracerProvider?) : TracerProvider {
    override fun get(instrumentationScopeName: String): Tracer = get(instrumentationScopeName, "")

    override fun get(instrumentationScopeName: String, instrumentationScopeVersion: String): Tracer =
        Tracer { name ->
            val provider = if (sdkReady()) {
                TracerProvider.noop()
            } else {
                own ?: GlobalOpenTelemetry.getOrNoop().tracerProvider
            }
            provider.get(instrumentationScopeName, instrumentationScopeVersion).spanBuilder(name)
        }
}

private fun carryToExecutor(builder: ClientOptions.Builder) {
    val field = builder.javaClass.getDeclaredField("completionExecutor").apply { isAccessible = true }
    val executor = field.get(builder) as Executor
    field.set(
        builder,
        Executor { task ->
            val asked = attempt { submitted.get() ?: Captured.now() }
            executor.execute {
                val previous = submitted.get()
                submitted.set(asked)
                try {
                    task.run()
                } finally {
                    submitted.set(previous)
                }
            }
        },
    )
}

private class SyncAnthropic(private val target: AnthropicClient, private val binding: Binding) :
    AnthropicClient by target, Wrapped {

    private val asyncView by lazy {
        binding.async(target.async(), AnthropicClientAsync::class.java) as AnthropicClientAsync
    }
    private val betaView by lazy {
        val beta = target.beta()
        complete<BetaService>(SyncBeta(beta, binding), beta)
    }

    override fun async(): AnthropicClientAsync = asyncView

    override fun beta(): BetaService = betaView

    override fun withOptions(modifier: Consumer<ClientOptions.Builder>): AnthropicClient =
        binding.sync(target.withOptions(modifier)) as AnthropicClient
}

private class SyncBeta(private val target: BetaService, private val binding: Binding) : BetaService by target {

    private val messagesView by lazy {
        val messages = target.messages()
        complete<MessageService>(SyncBetaMessages(messages, binding), messages)
    }

    override fun messages(): MessageService = messagesView

    override fun withOptions(modifier: Consumer<ClientOptions.Builder>): BetaService {
        val derived = binding.rebind(target.withOptions(modifier), Source.AtSend) as BetaService
        return complete<BetaService>(SyncBeta(derived, binding), derived)
    }
}

/** The beta messages service, whose helpers send after the call that creates them. */
private class SyncBetaMessages(private val target: MessageService, private val binding: Binding) :
    MessageService by target {

    /** A tool runner keeps the context of when it is made, even an empty one. */
    private fun forRunner(): MessageService =
        attempt { binding.rebind(target, Source.Fixed(Captured.now())) as MessageService } ?: target

    /** A thread takes the context of each send. */
    private fun forThread(): MessageService =
        attempt { binding.rebind(target, Source.AtEachSend(Captured.now())) as MessageService } ?: target

    override fun toolRunner(params: MessageCreateParams): BetaToolRunner = forRunner().toolRunner(params)

    override fun toolRunner(params: MessageCreateParams, requestOptions: RequestOptions): BetaToolRunner =
        forRunner().toolRunner(params, requestOptions)

    override fun toolRunner(params: ToolRunnerCreateParams): BetaToolRunner = forRunner().toolRunner(params)

    override fun toolRunner(params: ToolRunnerCreateParams, requestOptions: RequestOptions): BetaToolRunner =
        forRunner().toolRunner(params, requestOptions)

    override fun thread(params: ThreadCreateParams): BetaMessageThread = forThread().thread(params)

    override fun thread(params: ThreadCreateParams, requestOptions: RequestOptions): BetaMessageThread =
        forThread().thread(params, requestOptions)

    override fun <T : Any> thread(params: StructuredThreadCreateParams<T>): StructuredBetaMessageThread<T> =
        forThread().thread(params)

    override fun <T : Any> thread(
        params: StructuredThreadCreateParams<T>,
        requestOptions: RequestOptions,
    ): StructuredBetaMessageThread<T> = forThread().thread(params, requestOptions)

    override fun withOptions(modifier: Consumer<ClientOptions.Builder>): MessageService {
        val derived = binding.rebind(target.withOptions(modifier), Source.AtSend) as MessageService
        return complete<MessageService>(SyncBetaMessages(derived, binding), derived)
    }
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
        exchange.closing()
        try {
            response.close()
        } finally {
            safe { exchange.finish() }
        }
    }
}
