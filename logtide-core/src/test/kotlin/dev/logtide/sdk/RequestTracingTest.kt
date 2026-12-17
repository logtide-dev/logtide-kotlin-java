package dev.logtide.sdk

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RequestTracingTest {

    private val inbound = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00"

    @AfterEach
    fun teardown() {
        ActiveTraceContext.reset()
    }

    private class FakeServerSpan : ServerSpan {
        override val traceId = "a".repeat(32)
        override val spanId = "b".repeat(16)
        var routeSeen: String? = null
        var status: Int? = null
        var error: Throwable? = null
        var activated = 0
        var closed = 0
        var ended = 0
        override fun setRoute(route: String?) { routeSeen = route }
        override fun setStatusCode(code: Int) { status = code }
        override fun recordException(error: Throwable) { this.error = error }
        override fun activate(): AutoCloseable { activated++; return AutoCloseable { closed++ } }
        override fun coroutineContext(): CoroutineContext = EmptyCoroutineContext
        override fun end() { ended++ }
    }

    @Test
    fun `without opentelemetry the inbound traceparent flag and tracestate go on the scope`() {
        val scope = Scope()
        val headers = mapOf("traceparent" to inbound, "tracestate" to "a=1")
        val trace = RequestTracing.begin("GET", "/x", scope, { headers[it] })
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", trace.traceId)
        assertNull(trace.span)
        assertEquals(false, scope.traceSampled())
        assertEquals("a=1", scope.traceState())
    }

    @Test
    fun `without opentelemetry and without headers a w3c trace id is generated`() {
        val scope = Scope()
        val trace = RequestTracing.begin("GET", "/x", scope, { null })
        assertTrue(Regex("[0-9a-f]{32}").matches(trace.traceId))
        assertEquals(trace.traceId, scope.traceContext().first)
    }

    @Test
    fun `an active span wins and no server span is started`() {
        var started = false
        ActiveTraceContext.detailsProvider = { ActiveSpan("c".repeat(32), "d".repeat(16), true, null) }
        ActiveTraceContext.serverSpanStarter = { _, _, _ -> started = true; FakeServerSpan() }
        val scope = Scope()
        val trace = RequestTracing.begin("GET", "/x", scope, { null })
        assertEquals("c".repeat(32), trace.traceId)
        assertEquals("d".repeat(16), trace.spanId)
        assertNull(trace.span)
        assertTrue(!started)
        assertEquals("d".repeat(16), scope.traceContext().second)
    }

    @Test
    fun `the preset starts a server span and its ids are the request ids`() {
        val fake = FakeServerSpan()
        var seen: Triple<String, String, String?>? = null
        ActiveTraceContext.serverSpanStarter = { method, path, header ->
            seen = Triple(method, path, header("traceparent"))
            fake
        }
        val scope = Scope()
        val trace = RequestTracing.begin("get", "/x", scope, { if (it == "traceparent") inbound else null })
        assertEquals(Triple("GET", "/x", inbound), seen)
        assertSame(fake, trace.span)
        assertEquals(fake.traceId, trace.traceId)
        assertEquals(fake.spanId, scope.traceContext().second)

        trace.activate()
        trace.setRoute("/x/{id}")
        trace.setStatusCode(503)
        trace.recordException(IllegalStateException("boom"))
        trace.end()
        trace.end()
        assertEquals("/x/{id}", fake.routeSeen)
        assertEquals(503, fake.status)
        assertNotNull(fake.error)
        assertEquals(1, fake.activated)
        assertEquals(1, fake.closed)
        assertEquals(1, fake.ended)
    }

    @Test
    fun `a failing starter never breaks the request`() {
        ActiveTraceContext.serverSpanStarter = { _, _, _ -> error("no") }
        val trace = RequestTracing.begin("GET", "/x", Scope(), { null })
        assertNull(trace.span)
        assertTrue(trace.traceId.isNotEmpty())
    }
}
