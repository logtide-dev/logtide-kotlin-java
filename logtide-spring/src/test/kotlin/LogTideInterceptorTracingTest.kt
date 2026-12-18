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
        assertEquals(1, span.events.count { it.name == "exception" })
    }

    // ---- the final status decides ----

    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.NOT_FOUND)
    class MissingThing : RuntimeException("missing thing")

    class ClientAbortException : java.io.IOException("Broken pipe")

    // same simple name as Spring 6.1's class, which is not on the 6.1.1 test classpath
    class AsyncRequestNotUsableException : java.io.IOException("ServletOutputStream failed to write")

    private fun escaped(error: Exception, status: Int = 200) {
        val request = asyncRequest()
        val response = MockHttpServletResponse()
        interceptor.preHandle(request, response, Any())
        response.status = status
        interceptor.afterCompletion(request, response, Any(), error)
    }

    private fun statusCode(span: io.opentelemetry.sdk.trace.data.SpanData) =
        span.attributes.get(io.opentelemetry.api.common.AttributeKey.longKey("http.status_code"))

    @Test
    fun `an escaped ResponseStatusException is its own 4xx and not an error`() {
        escaped(org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "no"))
        val span = collector.spans.single()
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        assertEquals(404L, statusCode(span))
        assertEquals(1, span.events.count { it.name == "exception" })
    }

    @Test
    fun `an escaped ErrorResponse and ResponseStatus annotation map to their status`() {
        escaped(org.springframework.web.ErrorResponseException(org.springframework.http.HttpStatus.BAD_REQUEST))
        escaped(MissingThing())
        val (a, b) = collector.spans.toList()
        assertEquals(400L, statusCode(a))
        assertEquals(404L, statusCode(b))
        assertEquals(StatusCode.UNSET, a.status.statusCode)
        assertEquals(StatusCode.UNSET, b.status.statusCode)
    }

    @Test
    fun `an escaped error with no mapping stays an error`() {
        escaped(IllegalStateException("kaput"))
        val span = collector.spans.single()
        assertEquals(StatusCode.ERROR, span.status.statusCode)
        assertEquals("kaput", span.status.description)
        assertEquals(500L, statusCode(span))
    }

    @Test
    fun `a client that goes away is not an error`() {
        escaped(ClientAbortException())
        escaped(AsyncRequestNotUsableException())
        collector.spans.forEach {
            assertEquals(StatusCode.UNSET, it.status.statusCode)
            assertEquals(null, statusCode(it))
        }
        assertEquals(2, collector.spans.size)
    }

    @Test
    fun `without the preset no span is created and logs keep the inbound trace id`() {
        ActiveTraceContext.reset()
        handle(headers = mapOf("traceparent" to "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"))
        assertTrue(collector.spans.isEmpty())
        logs.forEach { assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", it.traceId) }
    }

    // ---- async requests: suspend controllers, Callable, DeferredResult, WebAsyncTask ----

    private fun asyncRequest(path: String = "/users/7"): MockHttpServletRequest {
        val request = MockHttpServletRequest("GET", path)
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/users/{id}")
        return request
    }

    @Test
    fun `an async request is one span and leaves nothing bound to the first thread`() {
        val request = asyncRequest()
        val response = MockHttpServletResponse()
        val start = System.currentTimeMillis()

        interceptor.preHandle(request, response, Any())
        request.isAsyncSupported = true
        request.startAsync()
        interceptor.afterConcurrentHandlingStarted(request, response, Any())

        // the pooled thread is clean again: nothing current, no scope, no client trace id
        assertEquals(null, ActiveTraceContext.current())
        assertEquals(null, ScopeContext.current().traceContext().first)
        assertEquals(null, client.getTraceId())
        assertTrue(collector.spans.isEmpty(), "the span must not end before the async work does")

        // async work finishes later, on a worker thread
        Thread.sleep(60)
        var inside: Pair<String, String>? = null
        val worker = Thread {
            // the real container redispatches the same request object
            request.dispatcherType = DispatcherType.ASYNC
            interceptor.preHandle(request, response, Any())
            inside = ActiveTraceContext.current()
            response.status = 201
            interceptor.afterCompletion(request, response, Any(), null)
            assertEquals(null, ActiveTraceContext.current())
        }
        worker.start()
        worker.join()

        val span = collector.spans.single()
        assertEquals("GET /users/{id}", span.name)
        assertEquals(span.traceId, inside!!.first)
        assertEquals(span.spanId, inside!!.second)
        assertEquals(201L, span.attributes.get(io.opentelemetry.api.common.AttributeKey.longKey("http.status_code")))
        assertTrue(
            span.endEpochNanos - span.startEpochNanos >= 55_000_000L,
            "duration must cover the async work, got ${(span.endEpochNanos - span.startEpochNanos) / 1_000_000} ms",
        )
        assertTrue(System.currentTimeMillis() - start >= 55)
        assertEquals(1, logs.count { it.message == "Request started" })
        assertEquals(1, logs.count { it.message == "Request completed" })
        logs.forEach { assertEquals(span.traceId, it.traceId) }
        assertEquals(null, ScopeContext.current().traceContext().first)
    }

    @Test
    fun `on a single thread the next request gets its own trace after an async one`() {
        val first = asyncRequest()
        val response = MockHttpServletResponse()
        interceptor.preHandle(first, response, Any())
        first.isAsyncSupported = true
        first.startAsync()
        interceptor.afterConcurrentHandlingStarted(first, response, Any())

        // same thread, next request, no traceparent
        handle(path = "/users/8")
        val second = collector.spans.single()
        assertTrue(!second.parentSpanContext.isValid, "the next request must not join the async trace")

        first.dispatcherType = DispatcherType.ASYNC
        interceptor.preHandle(first, response, Any())
        interceptor.afterCompletion(first, response, Any(), null)
        val spans = collector.spans.toList()
        assertEquals(2, spans.size)
        assertTrue(spans[0].traceId != spans[1].traceId)
    }

    @Test
    fun `an async request that completes without a dispatch is still ended once`() {
        val request = asyncRequest()
        val response = MockHttpServletResponse()
        interceptor.preHandle(request, response, Any())
        request.isAsyncSupported = true
        val context = request.startAsync()
        interceptor.afterConcurrentHandlingStarted(request, response, Any())

        response.status = 503
        val event = jakarta.servlet.AsyncEvent(context, request, response)
        val listeners = (context as org.springframework.mock.web.MockAsyncContext).listeners
        assertEquals(1, listeners.size)
        listeners.forEach { it.onComplete(event) }
        listeners.forEach { it.onComplete(event) }

        val span = collector.spans.single()
        assertEquals(StatusCode.ERROR, span.status.statusCode)
        assertEquals(1, logs.count { it.message == "Request completed" })
        assertEquals(null, ActiveTraceContext.current())
        assertEquals(null, ScopeContext.current().traceContext().first)
    }
}
