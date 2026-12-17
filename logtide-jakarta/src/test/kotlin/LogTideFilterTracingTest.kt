import dev.logtide.sdk.ActiveTraceContext
import dev.logtide.sdk.LogTideClient
import dev.logtide.sdk.ScopeContext
import dev.logtide.sdk.jakarta.LogTideFilter
import dev.logtide.sdk.models.LogEntry
import dev.logtide.sdk.models.LogTideClientOptions
import io.mockk.every
import io.mockk.mockk
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import jakarta.servlet.DispatcherType
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The filter with the OpenTelemetry preset: one trace for logs and spans. */
class LogTideFilterTracingTest {

    private val collector = SpanCollector()
    private val logs = CopyOnWriteArrayList<LogEntry>()
    private lateinit var client: LogTideClient
    private lateinit var filter: LogTideFilter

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
        filter = LogTideFilter(client, "svc")
    }

    @AfterEach
    fun teardown() {
        ActiveTraceContext.reset()
        ScopeContext.clear()
        client.setTraceId(null)
    }

    private fun request(
        headers: Map<String, String> = emptyMap(),
        attributes: Map<String, Any> = emptyMap(),
    ): HttpServletRequest {
        val request = mockk<HttpServletRequest>(relaxed = true)
        every { request.method } returns "GET"
        every { request.requestURI } returns "/users/7"
        every { request.dispatcherType } returns DispatcherType.REQUEST
        every { request.getHeader(any()) } answers { headers[firstArg<String>().lowercase()] }
        every { request.getAttribute(any()) } answers { attributes[firstArg()] }
        return request
    }

    private fun response(status: Int = 200): HttpServletResponse {
        val response = mockk<HttpServletResponse>(relaxed = true)
        every { response.status } returns status
        return response
    }

    @Test
    fun `a root server span shares its ids with the logs`() {
        filter.doFilter(request(), response(), FilterChain { _, _ -> })
        val span = collector.spans.single()
        assertEquals("GET", span.name)
        assertEquals(SpanKind.SERVER, span.kind)
        assertTrue(!span.parentSpanContext.isValid)
        assertEquals(2, logs.size)
        logs.forEach {
            assertEquals(span.traceId, it.traceId)
            assertEquals(span.spanId, it.spanId)
        }
    }

    @Test
    fun `the spring route pattern, when there is one, names the span`() {
        val attrs = mapOf<String, Any>("org.springframework.web.servlet.HandlerMapping.bestMatchingPattern" to "/users/{id}")
        filter.doFilter(request(attributes = attrs), response(), FilterChain { _, _ -> })
        assertEquals("GET /users/{id}", collector.spans.single().name)
    }

    @Test
    fun `an inbound traceparent is the parent`() {
        val headers = mapOf("traceparent" to "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
        filter.doFilter(request(headers), response(), FilterChain { _, _ -> })
        val span = collector.spans.single()
        assertEquals("00f067aa0ba902b7", span.parentSpanId)
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", span.traceId)
    }

    @Test
    fun `an exception escaping the chain is recorded and the span ends`() {
        assertFailsWith<IllegalStateException> {
            filter.doFilter(request(), response(), FilterChain { _, _ -> throw IllegalStateException("kaput") })
        }
        val span = collector.spans.single()
        assertEquals(StatusCode.ERROR, span.status.statusCode)
        val event = span.events.single { it.name == "exception" }
        assertEquals("kaput", event.attributes.get(AttributeKey.stringKey("exception.message")))
        assertNotNull(event.attributes.get(AttributeKey.stringKey("exception.stacktrace")))
        assertEquals(null, ActiveTraceContext.current())
    }

    @Test
    fun `a 5xx response marks the span as error`() {
        filter.doFilter(request(), response(status = 502), FilterChain { _, _ -> })
        assertEquals(StatusCode.ERROR, collector.spans.single().status.statusCode)
    }

    @Test
    fun `the span is current while the chain runs and restored afterwards`() {
        var inside: Pair<String, String>? = null
        filter.doFilter(request(), response(), FilterChain { _, _ -> inside = ActiveTraceContext.current() })
        assertEquals(collector.spans.single().traceId, inside!!.first)
        assertEquals(null, ActiveTraceContext.current())
    }
}
