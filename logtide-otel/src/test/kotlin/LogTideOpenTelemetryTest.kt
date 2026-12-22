import dev.logtide.sdk.testing.logtideServer
import dev.logtide.sdk.ActiveTraceContext
import dev.logtide.sdk.LogTideClient
import dev.logtide.sdk.SDK_NAME
import dev.logtide.sdk.SDK_VERSION
import dev.logtide.sdk.models.LogTideClientOptions
import dev.logtide.sdk.otel.LogTideOpenTelemetry
import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.sdk.trace.SdkTracerProvider
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class LogTideOpenTelemetryTest {

    private lateinit var otlpServer: MockWebServer
    private var provider: SdkTracerProvider? = null

    @BeforeEach
    fun setup() {
        otlpServer = logtideServer()
        otlpServer.start()
    }

    @AfterEach
    fun teardown() {
        ActiveTraceContext.reset()
        GlobalOpenTelemetry.resetForTest()
        provider?.shutdown()
        otlpServer.shutdown()
    }

    private fun createProvider(sampleRate: Double = 1.0): SdkTracerProvider {
        return LogTideOpenTelemetry.create(
            apiUrl = otlpServer.url("/").toString().removeSuffix("/"),
            apiKey = "lp_test",
            service = "otel-test",
            environment = "staging",
            release = "1.2.3",
            tracesSampleRate = sampleRate,
        ).also { provider = it }
    }

    @Test
    fun `exports spans to the logtide otlp endpoint`() {
        otlpServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val tracer = createProvider().get("test")

        tracer.spanBuilder("checkout").startSpan().end()
        provider!!.forceFlush().join(10, TimeUnit.SECONDS)

        val request = otlpServer.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(request)
        assertEquals("/v1/otlp/traces", request.path)
        assertEquals("lp_test", request.getHeader("X-API-Key"))
    }

    @Test
    fun `resource carries the service identity`() {
        // service.name / deployment.environment / service.version on the wire
        otlpServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val tracer = createProvider().get("test")
        tracer.spanBuilder("op").startSpan().end()
        provider!!.forceFlush().join(10, TimeUnit.SECONDS)

        val body = otlpServer.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
        assertTrue(body.contains("otel-test"), "service.name missing from export")
        assertTrue(body.contains("staging"), "deployment.environment missing from export")
        assertTrue(body.contains("1.2.3"), "service.version missing from export")
    }

    @Test
    fun `sample rate zero records nothing`() {
        val tracer = createProvider(sampleRate = 0.0).get("test")
        repeat(10) { tracer.spanBuilder("unsampled").startSpan().end() }
        provider!!.forceFlush().join(10, TimeUnit.SECONDS)

        assertEquals(0, otlpServer.requestCount)
    }

    @Test
    fun `logs inside a span carry its trace context`() {
        val tracer = createProvider().get("test")
        val ingestServer = logtideServer().also { it.start() }
        val client = LogTideClient(
            LogTideClientOptions(
                apiUrl = ingestServer.url("/").toString().removeSuffix("/"),
                apiKey = "lp_k",
                flushInterval = 60.seconds,
                service = "svc",
            )
        )
        try {
            val span = tracer.spanBuilder("checkout").startSpan()
            val scope = span.makeCurrent()
            client.info("inside span")
            scope.close()
            span.end()

            ingestServer.enqueue(MockResponse().setResponseCode(200))
            runBlocking { client.flush() }
            val body = ingestServer.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(
                body.contains("\"trace_id\":\"${span.spanContext.traceId}\""),
                "expected trace id ${span.spanContext.traceId} in: $body",
            )
            assertTrue(
                body.contains("\"span_id\":\"${span.spanContext.spanId}\""),
                "expected span id in body",
            )
        } finally {
            runBlocking { runCatching { client.close() } }
            ingestServer.shutdown()
        }
    }

    @Test
    fun `validates the sample rate`() {
        assertThrows<IllegalArgumentException> {
            LogTideOpenTelemetry.create(apiUrl = "http://h", apiKey = "k", service = "s", tracesSampleRate = 1.5)
        }
    }

    @Test
    fun `accepts a dsn`() {
        val p = LogTideOpenTelemetry.create(dsn = "https://lp_abc@logs.example.com", service = "s")
        assertNotNull(p)
        p.shutdown()
    }

    @Test
    fun `create keeps returning a bare provider and registers the hooks`() {
        createProvider()
        assertNotNull(ActiveTraceContext.serverSpanStarter)
        assertNotNull(ActiveTraceContext.clientSpanStarter)
        assertNotNull(ActiveTraceContext.detailsProvider)
    }

    @Test
    fun `createSdk registers the global instance and the w3c propagator`() {
        val sdk = LogTideOpenTelemetry.createSdk(
            apiUrl = otlpServer.url("/").toString().removeSuffix("/"),
            apiKey = "lp_test",
            service = "otel-test",
        )
        try {
            val fields = GlobalOpenTelemetry.get().propagators.textMapPropagator.fields()
            assertTrue("traceparent" in fields && "tracestate" in fields, "fields: $fields")
            // instrumentation libraries resolve tracers through the global instance
            val span = GlobalOpenTelemetry.getTracer("lib").spanBuilder("op").startSpan()
            assertTrue(span.spanContext.isValid)
            span.end()
            assertNotNull(ActiveTraceContext.serverSpanStarter)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `createSdk can skip the global registration`() {
        val sdk = LogTideOpenTelemetry.createSdk(
            apiUrl = "http://h", apiKey = "k", service = "s", registerGlobal = false,
        )
        try {
            assertTrue(GlobalOpenTelemetry.get().propagators.textMapPropagator.fields().isEmpty())
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `server spans use the sdk instrumentation scope`() {
        val collector = SpanCollector()
        testProvider(collector)
        val span = ActiveTraceContext.serverSpanStarter!!("GET", "/x") { null }!!
        span.setRoute("/x/{id}")
        span.end()
        val data = collector.spans.single()
        assertEquals("GET /x/{id}", data.name)
        assertEquals(SpanKind.SERVER, data.kind)
        assertEquals(SDK_NAME, data.instrumentationScopeInfo.name)
        assertEquals(SDK_VERSION, data.instrumentationScopeInfo.version)
        assertTrue(!data.parentSpanContext.isValid)
    }

    @Test
    fun `server span continues an inbound traceparent and ignores all zero ids`() {
        val collector = SpanCollector()
        testProvider(collector)
        val start = ActiveTraceContext.serverSpanStarter!!
        val headers = mapOf(
            "traceparent" to "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "tracestate" to "vendor=x",
        )
        start("GET", "/a") { headers[it] }!!.end()
        val zero = mapOf("traceparent" to "00-${"0".repeat(32)}-${"0".repeat(16)}-01")
        start("GET", "/b") { zero[it] }!!.end()

        val (a, b) = collector.spans.toList()
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", a.traceId)
        assertEquals("00f067aa0ba902b7", a.parentSpanId)
        assertEquals("x", a.spanContext.traceState.get("vendor"))
        assertTrue(!b.parentSpanContext.isValid)
        assertTrue(b.traceId != "0".repeat(32))
    }

    @Test
    fun `a recorded exception alone does not make the server span an error`() {
        val collector = SpanCollector()
        testProvider(collector)
        val start = ActiveTraceContext.serverSpanStarter!!

        val notFound = start("GET", "/a") { null }!!
        notFound.recordException(IllegalArgumentException("gone"))
        notFound.setStatusCode(404)
        notFound.end()

        val failed = start("GET", "/b") { null }!!
        failed.recordException(IllegalStateException("kaput"))
        failed.setStatusCode(500)
        failed.end()

        val (a, b) = collector.spans.toList()
        assertEquals(io.opentelemetry.api.trace.StatusCode.UNSET, a.status.statusCode)
        assertEquals(1, a.events.count { it.name == "exception" })
        assertEquals(io.opentelemetry.api.trace.StatusCode.ERROR, b.status.statusCode)
        assertEquals("kaput", b.status.description)
    }
}
