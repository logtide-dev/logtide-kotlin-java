package dev.logtide.sdk

import dev.logtide.sdk.testing.logtideServer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Outbound traceparent injection (conformance C25, spec 005 §2). */
class TraceparentInterceptorTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient.Builder()
        .addInterceptor(TraceparentInterceptor())
        .build()

    @BeforeEach
    fun setup() {
        server = logtideServer()
        server.start()
        server.enqueue(MockResponse().setResponseCode(200))
    }

    @AfterEach
    fun teardown() {
        ActiveTraceContext.reset()
        ScopeContext.clear()
        server.shutdown()
    }

    private fun call(builder: Request.Builder.() -> Unit = {}) {
        val request = Request.Builder().url(server.url("/")).apply(builder).build()
        client.newCall(request).execute().close()
    }

    private fun received(): String? =
        server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("traceparent")

    @Test
    fun `injects from the current scope`() {
        withScope { scope ->
            scope.setTraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7")
            call()
        }
        assertEquals("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", received())
    }

    @Test
    fun `generates a span id when the scope has none`() {
        withScope { scope ->
            scope.setTraceContext("4bf92f3577b34da6a3ce929d0e0e4736")
            call()
        }
        val header = received()
        assertNotNull(header)
        val parsed = TraceContext.parseTraceparent(header)
        assertNotNull(parsed)
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", parsed.traceId)
    }

    @Test
    fun `prefers the active span over the scope`() {
        ActiveTraceContext.provider = { "c".repeat(32) to "d".repeat(16) }
        withScope { scope ->
            scope.setTraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7")
            call()
        }
        assertEquals("00-${"c".repeat(32)}-${"d".repeat(16)}-01", received())
    }

    @Test
    fun `noop without trace context`() {
        call()
        assertNull(received())
    }

    @Test
    fun `does not override an existing header`() {
        withScope { scope ->
            scope.setTraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7")
            call { header("traceparent", "00-${"a".repeat(32)}-${"b".repeat(16)}-01") }
        }
        assertTrue(received()!!.contains("a".repeat(32)))
    }

    @Test
    fun `sends the real sampled flag and tracestate of the active span`() {
        ActiveTraceContext.detailsProvider = {
            ActiveSpan("c".repeat(32), "d".repeat(16), sampled = false, traceState = "vendor=x")
        }
        call()
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("00-${"c".repeat(32)}-${"d".repeat(16)}-00", request.getHeader("traceparent"))
        assertEquals("vendor=x", request.getHeader("tracestate"))
    }

    @Test
    fun `forwards the inbound flag and tracestate kept on the scope`() {
        withScope { scope ->
            scope.setTraceContext("4bf92f3577b34da6a3ce929d0e0e4736", null, false, "a=1")
            call()
        }
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(request.getHeader("traceparent")!!.endsWith("-00"))
        assertEquals("a=1", request.getHeader("tracestate"))
    }

    private class FakeClientSpan : ClientSpan {
        override val traceparent = "00-${"e".repeat(32)}-${"f".repeat(16)}-01"
        override val traceState: String? = "ot=th:8"
        var status: Int? = null
        var error: Throwable? = null
        var ended = 0
        override fun setStatusCode(code: Int) { status = code }
        override fun recordException(error: Throwable) { this.error = error }
        override fun end() { ended++ }
    }

    @Test
    fun `starts a client span and sends its traceparent and tracestate`() {
        val span = FakeClientSpan()
        var seen: Pair<String, String>? = null
        ActiveTraceContext.clientSpanStarter = { method, url -> seen = method to url; span }
        call()
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals(span.traceparent, request.getHeader("traceparent"))
        assertEquals("ot=th:8", request.getHeader("tracestate"))
        assertEquals("GET", seen!!.first)
        assertEquals(200, span.status)
        assertEquals(1, span.ended)
    }

    @Test
    fun `the client span ends and records the error when the call fails`() {
        val span = FakeClientSpan()
        ActiveTraceContext.clientSpanStarter = { _, _ -> span }
        server.shutdown()
        try {
            call()
        } catch (_: java.io.IOException) {
        }
        assertNotNull(span.error)
        assertEquals(1, span.ended)
    }

    @Test
    fun `no client span for a call that belongs to a scope trace without a span`() {
        var started = false
        ActiveTraceContext.clientSpanStarter = { _, _ -> started = true; FakeClientSpan() }
        withScope { scope ->
            scope.setTraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7")
            call()
        }
        assertTrue(!started)
        assertEquals("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", received())
    }
}
