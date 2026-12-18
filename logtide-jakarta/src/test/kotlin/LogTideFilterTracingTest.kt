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
import jakarta.servlet.AsyncContext
import jakarta.servlet.AsyncEvent
import jakarta.servlet.AsyncListener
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

    private var dispatcher = DispatcherType.REQUEST
    private val listeners = mutableListOf<AsyncListener>()

    private fun request(
        headers: Map<String, String> = emptyMap(),
        attributes: Map<String, Any> = emptyMap(),
        async: Boolean = false,
    ): HttpServletRequest {
        val request = mockk<HttpServletRequest>(relaxed = true)
        val attrs = attributes.toMutableMap()
        every { request.method } returns "GET"
        every { request.requestURI } returns "/users/7"
        every { request.dispatcherType } answers { dispatcher }
        every { request.getHeader(any()) } answers { headers[firstArg<String>().lowercase()] }
        every { request.getAttribute(any()) } answers { attrs[firstArg()] }
        every { request.setAttribute(any(), any()) } answers { attrs[firstArg()] = secondArg() }
        if (async) {
            val context = mockk<AsyncContext>(relaxed = true)
            every { context.addListener(any()) } answers { listeners.add(firstArg()) }
            every { request.isAsyncStarted } returns true
            every { request.asyncContext } returns context
        }
        return request
    }

    private fun complete(request: HttpServletRequest, response: HttpServletResponse) {
        val event = AsyncEvent(request.asyncContext, request, response)
        listeners.toList().forEach { it.onComplete(event) }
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

    // ---- async requests ----

    @Test
    fun `an async request is one span with the full duration and nothing left on the thread`() {
        val request = request(async = true)
        val response = response()
        filter.doFilter(request, response, FilterChain { _, _ -> })

        assertEquals(null, ActiveTraceContext.current())
        assertEquals(null, client.getTraceId())
        assertTrue(collector.spans.isEmpty(), "the span must stay open while the async work runs")
        assertEquals(1, listeners.size)

        Thread.sleep(60)
        every { response.status } returns 202
        var onWorker: Throwable? = null
        Thread { try { complete(request, response); complete(request, response) } catch (e: Throwable) { onWorker = e } }
            .also { it.start(); it.join() }
        assertEquals(null, onWorker)

        val span = collector.spans.single()
        assertEquals(202L, span.attributes.get(AttributeKey.longKey("http.status_code")))
        assertTrue(
            span.endEpochNanos - span.startEpochNanos >= 55_000_000L,
            "duration must cover the async work, got ${(span.endEpochNanos - span.startEpochNanos) / 1_000_000} ms",
        )
        assertEquals(1, logs.count { it.message == "Request started" })
        assertEquals(1, logs.count { it.message == "Request completed" })
        logs.forEach { assertEquals(span.traceId, it.traceId) }
    }

    @Test
    fun `on a single thread the next request gets its own trace after an async one`() {
        val asyncRequest = request(async = true)
        val asyncResponse = response()
        filter.doFilter(asyncRequest, asyncResponse, FilterChain { _, _ -> })

        var seen: Pair<String, String>? = null
        filter.doFilter(request(), response(), FilterChain { _, _ -> seen = ActiveTraceContext.current() })
        complete(asyncRequest, asyncResponse)

        val (second, first) = collector.spans.toList()
        assertTrue(!second.parentSpanContext.isValid)
        assertTrue(first.traceId != second.traceId)
        assertEquals(second.traceId, seen!!.first)
    }

    @Test
    fun `an async error and timeout are recorded and the span ends once`() {
        val request = request(async = true)
        val response = response(status = 500)
        filter.doFilter(request, response, FilterChain { _, _ -> })
        val event = AsyncEvent(request.asyncContext, request, response, java.util.concurrent.TimeoutException("slow"))
        listeners.forEach { it.onTimeout(event) }
        complete(request, response)
        complete(request, response)

        val span = collector.spans.single()
        assertEquals(StatusCode.ERROR, span.status.statusCode)
        assertEquals("slow", span.events.single { it.name == "exception" }.attributes.get(AttributeKey.stringKey("exception.message")))
        assertEquals(1, logs.count { it.message == "Request failed" })
    }

    @Test
    fun `an async redispatch reuses the span and logs nothing twice`() {
        val request = request(async = true)
        val response = response()
        filter.doFilter(request, response, FilterChain { _, _ -> })

        dispatcher = DispatcherType.ASYNC
        var inside: Pair<String, String>? = null
        filter.doFilter(request, response, FilterChain { _, _ -> inside = ActiveTraceContext.current() })
        assertEquals(null, ActiveTraceContext.current())
        assertTrue(collector.spans.isEmpty())
        complete(request, response)

        val span = collector.spans.single()
        assertEquals(span.traceId, inside!!.first)
        assertEquals(span.spanId, inside!!.second)
        assertEquals(1, logs.count { it.message == "Request started" })
        dispatcher = DispatcherType.REQUEST
    }

    // ---- the final status decides ----

    class ClientAbortException : java.io.IOException("Broken pipe")

    private fun status(span: io.opentelemetry.sdk.trace.data.SpanData) =
        span.attributes.get(AttributeKey.longKey("http.status_code"))

    @Test
    fun `an exception that the container answers with a 4xx is not an error`() {
        assertFailsWith<IllegalStateException> {
            filter.doFilter(request(), response(status = 404), FilterChain { _, _ -> throw IllegalStateException("gone") })
        }
        val span = collector.spans.single()
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        assertEquals(404L, status(span))
        assertEquals(1, span.events.count { it.name == "exception" })
    }

    @Test
    fun `an escaped error with no status yet is a 500 error`() {
        assertFailsWith<IllegalStateException> {
            filter.doFilter(request(), response(status = 200), FilterChain { _, _ -> throw IllegalStateException("kaput") })
        }
        val span = collector.spans.single()
        assertEquals(StatusCode.ERROR, span.status.statusCode)
        assertEquals("kaput", span.status.description)
        assertEquals(500L, status(span))
    }

    @Test
    fun `a client that goes away is not an error`() {
        assertFailsWith<ClientAbortException> {
            filter.doFilter(request(), response(status = 200), FilterChain { _, _ -> throw ClientAbortException() })
        }
        val span = collector.spans.single()
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        assertEquals(null, status(span))
        assertEquals(1, span.events.count { it.name == "exception" })
    }
}
