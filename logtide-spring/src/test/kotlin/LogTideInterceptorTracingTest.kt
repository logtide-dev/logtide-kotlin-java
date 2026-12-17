import dev.logtide.sdk.ActiveTraceContext
import dev.logtide.sdk.LogTideClient
import dev.logtide.sdk.ScopeContext
import dev.logtide.sdk.models.LogEntry
import dev.logtide.sdk.models.LogTideClientOptions
import dev.logtide.sdk.spring.LogTideInterceptor
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import jakarta.servlet.DispatcherType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.servlet.HandlerMapping
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The interceptor with the OpenTelemetry preset: one trace for logs and spans. */
class LogTideInterceptorTracingTest {

    private val collector = SpanCollector()
    private val logs = CopyOnWriteArrayList<LogEntry>()
    private lateinit var client: LogTideClient
    private lateinit var interceptor: LogTideInterceptor

    @BeforeEach
    fun setup() {
        testProvider(collector)
        client = LogTideClient(
            LogTideClientOptions(
                apiUrl = "http://127.0.0.1:1",
                apiKey = "k",
                flushInterval = 60.seconds,
                beforeSend = { logs.add(it); null },
            )
        )
        interceptor = LogTideInterceptor(client, "svc")
    }

    @AfterEach
    fun teardown() {
        ActiveTraceContext.reset()
        ScopeContext.clear()
        client.setTraceId(null)
    }

    private fun handle(
        path: String = "/users/7",
        pattern: String? = "/users/{id}",
        headers: Map<String, String> = emptyMap(),
        status: Int = 200,
        error: Exception? = null,
        dispatcher: DispatcherType = DispatcherType.REQUEST,
    ) {
        val request = MockHttpServletRequest("GET", path)
        request.dispatcherType = dispatcher
        headers.forEach { (k, v) -> request.addHeader(k, v) }
        pattern?.let { request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, it) }
        val response = MockHttpServletResponse()
        interceptor.preHandle(request, response, Any())
        response.status = status
        interceptor.afterCompletion(request, response, Any(), error)
    }

    @Test
    fun `a root server span named by the route pattern shares ids with the logs`() {
        handle()
        val span = collector.spans.single()
        assertEquals("GET /users/{id}", span.name)
        assertEquals(SpanKind.SERVER, span.kind)
        assertTrue(!span.parentSpanContext.isValid)
        assertEquals("/users/{id}", span.attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("http.route")))
        assertEquals(200L, span.attributes.get(io.opentelemetry.api.common.AttributeKey.longKey("http.status_code")))
        assertEquals(2, logs.size)
        logs.forEach {
            assertEquals(span.traceId, it.traceId)
            assertEquals(span.spanId, it.spanId)
        }
    }

    @Test
    fun `without a matched handler the name is only the method`() {
        handle(path = "/nope/123", pattern = null)
        assertEquals("GET", collector.spans.single().name)
        handle(path = "/static/a.css", pattern = "/**")
        assertEquals("GET", collector.spans.last().name)
    }

    @Test
    fun `an inbound traceparent is the parent`() {
        handle(headers = mapOf("traceparent" to "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"))
        val span = collector.spans.single()
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", span.traceId)
        assertEquals("00f067aa0ba902b7", span.parentSpanId)
        logs.forEach { assertEquals(span.traceId, it.traceId) }
    }

    @Test
    fun `an unsampled inbound traceparent exports nothing but logs keep the trace id`() {
        handle(headers = mapOf("traceparent" to "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00"))
        assertTrue(collector.spans.isEmpty())
        assertEquals(2, logs.size)
        logs.forEach { assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", it.traceId) }
    }

    @Test
    fun `an exception is recorded and a 5xx marks the span as error`() {
        handle(status = 500, error = IllegalStateException("kaput"))
        val span = collector.spans.single()
        assertEquals(StatusCode.ERROR, span.status.statusCode)
        assertEquals("kaput", span.status.description)
        val event = span.events.single { it.name == "exception" }
        assertEquals(
            "java.lang.IllegalStateException",
            event.attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("exception.type")),
        )
        assertNotNull(event.attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("exception.stacktrace")))
    }

    @Test
    fun `a 503 without an exception is an error`() {
        handle(status = 503)
        assertEquals(StatusCode.ERROR, collector.spans.single().status.statusCode)
    }

    @Test
    fun `an existing active span is used and no second one is created`() {
        val outer = ActiveTraceContext.serverSpanStarter!!("GET", "/x") { null }!!
        outer.activate().use {
            handle()
        }
        outer.end()
        assertEquals(1, collector.spans.size)
        logs.forEach { assertEquals(outer.traceId, it.traceId) }
    }

    @Test
    fun `the span is current while the handler runs and restored afterwards`() {
        val request = MockHttpServletRequest("GET", "/users/7")
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/users/{id}")
        val response = MockHttpServletResponse()
        assertEquals(null, ActiveTraceContext.current())
        interceptor.preHandle(request, response, Any())
        assertNotNull(ActiveTraceContext.current())
        interceptor.afterCompletion(request, response, Any(), null)
        assertEquals(null, ActiveTraceContext.current())
    }

    @Test
    fun `an error dispatch is left alone`() {
        handle(dispatcher = DispatcherType.ERROR)
        assertTrue(collector.spans.isEmpty())
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `an exception resolved to a 404 is not recorded as an error`() {
        val request = MockHttpServletRequest("GET", "/nope")
        request.setAttribute(
            org.springframework.web.servlet.DispatcherServlet.EXCEPTION_ATTRIBUTE,
            IllegalArgumentException("no resource"),
        )
        val response = MockHttpServletResponse()
        interceptor.preHandle(request, response, Any())
        response.status = 404
        interceptor.afterCompletion(request, response, Any(), null)
        val span = collector.spans.single()
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        assertTrue(span.events.none { it.name == "exception" })
    }

    @Test
    fun `without the preset no span is created and logs keep the inbound trace id`() {
        ActiveTraceContext.reset()
        handle(headers = mapOf("traceparent" to "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"))
        assertTrue(collector.spans.isEmpty())
        logs.forEach { assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", it.traceId) }
    }
}
