package dev.logtide.sdk.otel

import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.data.LinkData
import io.opentelemetry.sdk.trace.samplers.Sampler
import io.opentelemetry.sdk.trace.samplers.SamplingResult

/**
 * Parent-based sampler for LogTide.
 *
 * The rate applies only to root spans and is decided by trace id: with
 * `T = ceil((1 - rate) * 2^56)` and `R` the last 56 bits of the trace id, a
 * root is kept when `R >= T`. A kept root with `0 < rate < 1` carries
 * `ot=th:<T as 14 hex digits, trailing zeros removed>` in its tracestate so
 * LogTide can scale the counts by the sampling weight. Children and spans with
 * a remote parent follow the parent's decision and keep its tracestate.
 */
object LogTideSampler {

    private const val TWO_POW_56 = 72057594037927936.0

    @JvmStatic
    fun create(rate: Double): Sampler {
        require(rate in 0.0..1.0) { "rate must be between 0.0 and 1.0" }
        return Sampler.parentBased(RootSampler(rate))
    }

    /** `ceil((1 - rate) * 2^56)`. */
    internal fun threshold(rate: Double): Long = Math.ceil((1.0 - rate) * TWO_POW_56).toLong()

    /** Threshold as 14 hex digits with trailing zeros removed. */
    internal fun thresholdHex(threshold: Long): String =
        java.lang.Long.toHexString(threshold).padStart(14, '0').trimEnd('0')

    private class RootSampler(private val rate: Double) : Sampler {
        private val threshold = threshold(rate)
        private val result: SamplingResult =
            if (rate > 0.0 && rate < 1.0) ThresholdResult(thresholdHex(threshold))
            else SamplingResult.recordAndSample()

        override fun shouldSample(
            parentContext: Context,
            traceId: String,
            name: String,
            spanKind: SpanKind,
            attributes: Attributes,
            parentLinks: MutableList<LinkData>,
        ): SamplingResult {
            if (rate <= 0.0) return SamplingResult.drop()
            if (rate >= 1.0) return SamplingResult.recordAndSample()
            val r = java.lang.Long.parseLong(traceId.substring(traceId.length - 14), 16)
            return if (r >= threshold) result else SamplingResult.drop()
        }

        override fun getDescription(): String = "LogTideRootSampler{$rate}"
    }

    private class ThresholdResult(private val th: String) : SamplingResult {
        override fun getDecision() = io.opentelemetry.sdk.trace.samplers.SamplingDecision.RECORD_AND_SAMPLE

        override fun getAttributes(): Attributes = Attributes.empty()

        override fun getUpdatedTraceState(parentTraceState: TraceState): TraceState =
            parentTraceState.toBuilder().put("ot", "th:$th").build()
    }
}
