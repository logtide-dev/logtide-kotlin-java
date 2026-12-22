package dev.logtide.sdk.otel

import dev.logtide.sdk.ActiveSpan
import dev.logtide.sdk.ActiveTraceContext
import dev.logtide.sdk.Dsn
import dev.logtide.sdk.Hostname
import dev.logtide.sdk.SDK_NAME
import dev.logtide.sdk.SDK_VERSION
import dev.logtide.sdk.models.ClientMetrics
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.context.propagation.TextMapPropagator
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SpanProcessor
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * OpenTelemetry tracing preset for LogTide (OTel-native path).
 *
 * One call configures the official OpenTelemetry SDK to export spans to a
 * LogTide instance, and wires the active span's trace context into every log
 * entry captured by `LogTideClient` (log/trace correlation):
 *
 * ```kotlin
 * val provider = LogTideOpenTelemetry.create(
 *     dsn = "https://lp_key@logs.example.com",
 *     service = "checkout",
 *     environment = "production",
 * )
 * val tracer = provider.get("my-app")
 * ```
 *
 * `create` returns a bare tracer provider. To also register the global
 * OpenTelemetry instance and the W3C propagator, so instrumentation libraries
 * pick it up, use [createSdk]. Call `shutdown()` on application exit.
 *
 * Once configured, the Spring, Ktor and Jakarta integrations open a SERVER
 * span per request (unless an active span exists) and `TraceparentInterceptor`
 * opens a CLIENT span per outbound call.
 */
object LogTideOpenTelemetry {

    private val SERVICE_NAME: AttributeKey<String> = AttributeKey.stringKey("service.name")
    private val DEPLOYMENT_ENVIRONMENT: AttributeKey<String> =
        AttributeKey.stringKey("deployment.environment")
    private val SERVICE_VERSION: AttributeKey<String> = AttributeKey.stringKey("service.version")
    private val HOST_NAME: AttributeKey<String> = AttributeKey.stringKey("host.name")

    /**
     * Builds the tracer provider and wires log correlation and the span hooks
     * of the web integrations. Does not register anything globally.
     */
    @JvmOverloads
    fun create(
        apiUrl: String? = null,
        apiKey: String? = null,
        dsn: String? = null,
        service: String,
        environment: String? = null,
        release: String? = null,
        tracesSampleRate: Double = 1.0,
        /** `host.name` of the spans: the host's own when null, none when empty. */
        hostname: String? = null,
    ): SdkTracerProvider {
        val provider = buildProvider(apiUrl, apiKey, dsn, service, environment, release, tracesSampleRate, hostname)
        install(provider)
        return provider
    }

    /**
     * Same configuration as [create], returned as an [OpenTelemetrySdk] that is
     * registered as the global OpenTelemetry (when [registerGlobal] is true)
     * with the W3C trace context and baggage propagators, so instrumentation
     * libraries and `GlobalOpenTelemetry.get()` use it. Throws
     * `IllegalStateException` when a global instance is already set. Call
     * `sdk.close()` on application exit.
     */
    @JvmOverloads
    @JvmStatic
    fun createSdk(
        apiUrl: String? = null,
        apiKey: String? = null,
        dsn: String? = null,
        service: String,
        environment: String? = null,
        release: String? = null,
        tracesSampleRate: Double = 1.0,
        registerGlobal: Boolean = true,
        hostname: String? = null,
    ): OpenTelemetrySdk {
        val provider = buildProvider(apiUrl, apiKey, dsn, service, environment, release, tracesSampleRate, hostname)
        val builder = OpenTelemetrySdk.builder()
            .setTracerProvider(provider)
            .setPropagators(
                ContextPropagators.create(
                    TextMapPropagator.composite(
                        W3CTraceContextPropagator.getInstance(),
                        W3CBaggagePropagator.getInstance(),
                    )
                )
            )
        val sdk = try {
            if (registerGlobal) builder.buildAndRegisterGlobal() else builder.build()
        } catch (e: RuntimeException) {
            provider.shutdown()
            throw e
        }
        install(provider)
        return sdk
    }

    /**
     * Wire an existing tracer provider into LogTide: log correlation with the
     * active span, SERVER spans in the web integrations and CLIENT spans in
     * `TraceparentInterceptor`. Called by [create] and [createSdk]; use it
     * directly when you build the provider yourself (pair it with
     * [LogTideSampler.create]).
     */
    @JvmStatic
    fun install(provider: SdkTracerProvider) {
        val tracer = provider.get(SDK_NAME, SDK_VERSION)
        installed = tracer
        installedProvider = provider

        // Log/trace correlation: entries captured inside an active span carry
        // its trace context (resolution: explicit -> active span -> scope).
        ActiveTraceContext.detailsProvider = {
            val context = Span.current().spanContext
            if (context.isValid) {
                ActiveSpan(
                    context.traceId,
                    context.spanId,
                    context.isSampled,
                    context.traceState.takeUnless { it.isEmpty }?.let(::traceStateHeader),
                )
            } else {
                null
            }
        }
        ActiveTraceContext.provider = {
            val context = Span.current().spanContext
            if (context.isValid) context.traceId to context.spanId else null
        }
        ActiveTraceContext.serverSpanStarter = { method, path, header ->
            OtelServerSpan.start(tracer, method, path, header)
        }
        ActiveTraceContext.clientSpanStarter = { method, url ->
            OtelClientSpan.start(tracer, method, url)
        }
    }

    @Volatile
    private var installed: Tracer? = null

    /**
     * The tracer of the installed preset, or null when nothing is installed (or
     * [ActiveTraceContext.reset] removed it). Used by `logtide-ai`.
     */
    @JvmStatic
    fun tracer(): Tracer? = installed.takeIf { ActiveTraceContext.serverSpanStarter != null }

    @Volatile
    private var installedProvider: SdkTracerProvider? = null

    private val beforeShutdown = CopyOnWriteArrayList<Runnable>()

    private val shutdownHook by lazy {
        // at process end: finish what is open, then send it
        Runtime.getRuntime().addShutdownHook(
            Thread {
                runBeforeShutdown()
                installedProvider?.forceFlush()?.join(10, TimeUnit.SECONDS)
            }
        )
    }

    /**
     * Run [action] before the preset's provider shuts down and when the JVM
     * exits, while spans can still be sent. Used by `logtide-ai`.
     */
    @JvmStatic
    fun beforeShutdown(action: Runnable) {
        beforeShutdown.add(action)
        shutdownHook
    }

    /**
     * A span processor for a tracer provider you build yourself: add it before
     * your exporter's processor so that spans still open when the provider shuts
     * down are ended and sent. [create] and [createSdk] already have it.
     */
    @JvmStatic
    fun openSpansProcessor(): SpanProcessor = object : SpanProcessor {
        override fun onStart(parentContext: Context, span: ReadWriteSpan) {}
        override fun isStartRequired() = false
        override fun onEnd(span: ReadableSpan) {}
        override fun isEndRequired() = false
        override fun shutdown(): CompletableResultCode {
            runBeforeShutdown()
            return CompletableResultCode.ofSuccess()
        }
    }

    private fun runBeforeShutdown() {
        beforeShutdown.forEach {
            try {
                it.run()
            } catch (_: Exception) {
                // one listener must not keep the others, or the shutdown, from running
            }
        }
    }

    @Volatile
    private var spans: SpanDeliveryProcessor? = null

    /**
     * What became of the spans of the last provider the preset built, counted
     * as the logs are (`logsSent` is spans sent). Null before [create].
     */
    @JvmStatic
    fun spanMetrics(): ClientMetrics? = spans?.stats()?.let {
        ClientMetrics(it.sent, it.dropped, it.errors, it.retries, it.avgLatencyMs, it.circuitBreakerTrips)
    }

    private fun traceStateHeader(state: io.opentelemetry.api.trace.TraceState): String {
        val parts = mutableListOf<String>()
        state.forEach { key, value -> parts.add("$key=$value") }
        return parts.joinToString(",")
    }

    private fun buildProvider(
        apiUrl: String?,
        apiKey: String?,
        dsn: String?,
        service: String,
        environment: String?,
        release: String?,
        tracesSampleRate: Double,
        hostname: String?,
    ): SdkTracerProvider {
        var url = apiUrl
        var key = apiKey
        if (dsn != null) {
            val parts = Dsn.parse(dsn)
            url = url ?: parts.apiUrl
            key = key ?: parts.apiKey
        }
        require(!url.isNullOrBlank() && !key.isNullOrBlank()) {
            "Either dsn or apiUrl + apiKey must be provided"
        }
        require(tracesSampleRate in 0.0..1.0) {
            "tracesSampleRate must be between 0.0 and 1.0"
        }

        val attributes = Attributes.builder().put(SERVICE_NAME, service)
        environment?.let { attributes.put(DEPLOYMENT_ENVIRONMENT, it) }
        release?.let { attributes.put(SERVICE_VERSION, it) }
        Hostname.resolve(hostname)?.let { attributes.put(HOST_NAME, it) }

        val delivery = SpanDeliveryProcessor("${url.trimEnd('/')}/v1/otlp/traces", key)
        spans = delivery
        // spans still buffered are sent when the JVM exits
        shutdownHook

        return SdkTracerProvider.builder()
            .setResource(Resource.getDefault().merge(Resource.create(attributes.build())))
            .setSampler(LogTideSampler.create(tracesSampleRate))
            .addSpanProcessor(openSpansProcessor())
            .addSpanProcessor(delivery)
            .build()
    }
}
