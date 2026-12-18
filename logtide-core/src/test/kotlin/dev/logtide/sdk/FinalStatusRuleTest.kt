package dev.logtide.sdk

import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The final HTTP status decides whether a server span is an error. */
class FinalStatusRuleTest {

    private class Recorder : ServerSpan {
        override val traceId = "a".repeat(32)
        override val spanId = "b".repeat(16)
        val events = mutableListOf<Throwable>()
        var status: Int? = null
        override fun setRoute(route: String?) {}
        override fun setStatusCode(code: Int) { status = code }
        override fun recordException(error: Throwable) { events.add(error) }
        override fun activate() = AutoCloseable {}
        override fun coroutineContext(): CoroutineContext = EmptyCoroutineContext
        override fun end() {}
    }

    private fun trace(rec: Recorder) = RequestTrace("a".repeat(32), "b".repeat(16), rec)

    class ClientAbortException(cause: Throwable? = null) : IOException("Broken pipe", cause)

    @Test
    fun `a resolved exception keeps the event and the status the handler answered`() {
        val rec = Recorder()
        trace(rec).complete(404, IllegalArgumentException("x"), escaped = false)
        assertEquals(1, rec.events.size)
        assertEquals(404, rec.status)
    }

    @Test
    fun `an escaped error with a 4xx response keeps that status`() {
        val rec = Recorder()
        trace(rec).complete(400, IllegalStateException("x"), escaped = true)
        assertEquals(400, rec.status)
    }

    @Test
    fun `an escaped error with no mapped status is a 500`() {
        val rec = Recorder()
        trace(rec).complete(200, IllegalStateException("boom"), escaped = true)
        assertEquals(500, rec.status)
        assertEquals(1, rec.events.size)
    }

    @Test
    fun `a client that goes away is recorded but not an error and has no status`() {
        val rec = Recorder()
        trace(rec).complete(200, RuntimeException("wrapped", ClientAbortException()), escaped = true)
        assertEquals(1, rec.events.size)
        assertNull(rec.status)
    }

    @Test
    fun `no error just records the status`() {
        val rec = Recorder()
        trace(rec).complete(503, null, escaped = false)
        assertEquals(503, rec.status)
        assertTrue(rec.events.isEmpty())
    }

    @Test
    fun `client abort detection looks at the cause chain by class name`() {
        assertTrue(HttpFailures.isClientAbort(ClientAbortException()))
        assertTrue(HttpFailures.isClientAbort(IllegalStateException("x", ClientAbortException())))
        assertTrue(HttpFailures.isClientAbort(java.util.concurrent.CancellationException()))
        assertTrue(!HttpFailures.isClientAbort(IllegalStateException("x")))
    }
}
