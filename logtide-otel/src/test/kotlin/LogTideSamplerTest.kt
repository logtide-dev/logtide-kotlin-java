import dev.logtide.sdk.ActiveTraceContext
import dev.logtide.sdk.otel.LogTideSampler
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.samplers.SamplingDecision
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogTideSamplerTest {

    @AfterEach
    fun teardown() {
        ActiveTraceContext.reset()
    }

    private fun traceIdWithR(r: Long): String = "ab".repeat(2) + "0".repeat(14) + r.toString(16).padStart(14, '0')

    private fun root(rate: Double, r: Long) = LogTideSampler.create(rate).shouldSample(
        Context.root(), traceIdWithR(r), "op", SpanKind.SERVER, Attributes.empty(), mutableListOf(),
    )

    @Test
    fun `rate one keeps everything without tracestate`() {
        val result = root(1.0, 0)
        assertEquals(SamplingDecision.RECORD_AND_SAMPLE, result.decision)
        assertTrue(result.getUpdatedTraceState(TraceState.getDefault()).isEmpty)
    }

    @Test
    fun `rate zero drops everything`() {
        assertEquals(SamplingDecision.DROP, root(0.0, Long.MAX_VALUE shr 8).decision)
    }

    @Test
    fun `root decision follows the threshold`() {
        val t = Math.ceil((1.0 - 0.25) * 72057594037927936.0).toLong()
        assertEquals(SamplingDecision.RECORD_AND_SAMPLE, root(0.25, t).decision)
        assertEquals(SamplingDecision.DROP, root(0.25, t - 1).decision)
    }

    @Test
    fun `sampled root carries the threshold as ot tracestate`() {
        // rate 0.5 -> T = 2^55 = 0x80000000000000 -> "8"
        val result = root(0.5, (1L shl 55) + 5)
        assertEquals("th:8", result.getUpdatedTraceState(TraceState.getDefault()).get("ot"))
        // rate 0.25 -> T = 0xC0000000000000 -> "c"
        assertEquals("th:c", root(0.25, 0xC0000000000000L).getUpdatedTraceState(TraceState.getDefault()).get("ot"))
    }

    private fun remote(sampled: Boolean, state: TraceState = TraceState.getDefault()): Context =
        Context.root().with(
            Span.wrap(
                SpanContext.createFromRemoteParent(
                    "4bf92f3577b34da6a3ce929d0e0e4736",
                    "00f067aa0ba902b7",
                    if (sampled) TraceFlags.getSampled() else TraceFlags.getDefault(),
                    state,
                )
            )
        )

    @Test
    fun `a sampled remote parent wins over the rate and keeps its tracestate`() {
        val state = TraceState.builder().put("vendor", "x").build()
        val result = LogTideSampler.create(0.0).shouldSample(
            remote(true, state), "4bf92f3577b34da6a3ce929d0e0e4736", "op", SpanKind.SERVER, Attributes.empty(), mutableListOf(),
        )
        assertEquals(SamplingDecision.RECORD_AND_SAMPLE, result.decision)
        assertEquals("x", result.getUpdatedTraceState(state).get("vendor"))
        assertNull(result.getUpdatedTraceState(state).get("ot"))
    }

    @Test
    fun `an unsampled remote parent is not exported`() {
        val result = LogTideSampler.create(1.0).shouldSample(
            remote(false), "4bf92f3577b34da6a3ce929d0e0e4736", "op", SpanKind.SERVER, Attributes.empty(), mutableListOf(),
        )
        assertEquals(SamplingDecision.DROP, result.decision)
    }

    @Test
    fun `children follow the root and keep the tracestate end to end`() {
        val collector = SpanCollector()
        val tracer = testProvider(collector, rate = 0.5).get("t")
        repeat(80) {
            val parent = tracer.spanBuilder("root").startSpan()
            parent.makeCurrent().use {
                tracer.spanBuilder("child").startSpan().end()
            }
            parent.end()
        }
        val roots = collector.spans.filter { it.name == "root" }
        val children = collector.spans.filter { it.name == "child" }
        assertTrue(roots.isNotEmpty() && roots.size < 80, "expected a partial sample, got ${roots.size}")
        assertEquals(roots.size, children.size)
        collector.spans.forEach { assertEquals("th:8", it.spanContext.traceState.get("ot")) }
    }

    @Test
    fun `rejects rates outside 0 to 1`() {
        assertThrows<IllegalArgumentException> { LogTideSampler.create(1.2) }
    }
}
