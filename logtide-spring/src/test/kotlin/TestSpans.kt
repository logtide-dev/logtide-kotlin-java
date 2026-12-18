import dev.logtide.sdk.otel.LogTideOpenTelemetry
import dev.logtide.sdk.otel.LogTideSampler
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import java.util.concurrent.CopyOnWriteArrayList

/** Collects finished spans in memory. */
class SpanCollector : SpanExporter {
    val spans = CopyOnWriteArrayList<SpanData>()

    override fun export(batch: MutableCollection<SpanData>): CompletableResultCode {
        spans.addAll(batch)
        return CompletableResultCode.ofSuccess()
    }

    override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

    override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
}

/** A provider with LogTide's sampler, exporting to [collector], wired like the preset. */
fun testProvider(collector: SpanCollector, rate: Double = 1.0): SdkTracerProvider =
    SdkTracerProvider.builder()
        .setSampler(LogTideSampler.create(rate))
        .addSpanProcessor(SimpleSpanProcessor.create(collector))
        .build()
        .also { LogTideOpenTelemetry.install(it) }
