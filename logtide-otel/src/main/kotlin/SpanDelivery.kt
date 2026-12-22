package dev.logtide.sdk.otel

import dev.logtide.sdk.transport.Delivery
import dev.logtide.sdk.transport.DeliveryOptions
import dev.logtide.sdk.transport.DeliveryStats
import dev.logtide.sdk.transport.IngestHttp
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SpanProcessor
import io.opentelemetry.sdk.trace.data.SpanData
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import kotlin.concurrent.thread

private const val TIMEOUT_MS = 10_000L
private const val MAX_EXACT = 9_007_199_254_740_991L

/** One span as it goes on the wire, with what it shares with others. */
private class Encoded(val resource: String, val scope: String, val span: ByteArray)

/**
 * Sends sampled spans to LogTide with the delivery rules of the logs: bounded
 * buffer, one request at a time, kept through an outage, split when refused.
 * The stock OTLP exporter does not say why a request failed, so the spans are
 * written here as OTLP/JSON.
 */
internal class SpanDeliveryProcessor(url: String, apiKey: String) : SpanProcessor {

    private val http = IngestHttp(url, apiKey)

    private val delivery = Delivery<Encoded>(
        options = DeliveryOptions(),
        send = { spans -> http.post(body(spans)) },
        sizeOf = { it.span.size },
        // the resource and the scopes around the spans
        envelopeBytes = 8 * 1024,
        name = "logtide-spans",
        onWarning = { LoggerFactory.getLogger(SpanDeliveryProcessor::class.java).warn("LogTide: {}", it) },
    )

    fun stats(): DeliveryStats = delivery.snapshot()

    override fun onStart(parentContext: Context, span: ReadWriteSpan) {}

    override fun isStartRequired() = false

    override fun onEnd(span: ReadableSpan) {
        if (!span.spanContext.isSampled) return
        val encoded = try {
            encode(span.toSpanData())
        } catch (e: Exception) {
            null
        }
        if (encoded == null) delivery.drop() else delivery.add(encoded)
    }

    override fun isEndRequired() = true

    override fun forceFlush(): CompletableResultCode = async { delivery.flush(TIMEOUT_MS) }

    override fun shutdown(): CompletableResultCode = async {
        delivery.close(TIMEOUT_MS)
        http.close()
        true
    }

    private fun async(work: () -> Boolean): CompletableResultCode {
        val result = CompletableResultCode()
        thread(isDaemon = true, name = "logtide-spans-flush") {
            val done = try {
                work()
            } catch (e: Exception) {
                false
            }
            if (done) result.succeed() else result.fail()
        }
        return result
    }

    private fun body(spans: List<Encoded>): ByteArray {
        val out = ByteArrayOutputStream()
        fun write(text: String) = out.write(text.toByteArray())
        write("{\"resourceSpans\":[")
        spans.groupBy { it.resource }.entries.forEachIndexed { r, (resource, ofResource) ->
            if (r > 0) write(",")
            write("{\"resource\":$resource,\"scopeSpans\":[")
            ofResource.groupBy { it.scope }.entries.forEachIndexed { s, (scope, ofScope) ->
                if (s > 0) write(",")
                write("{\"scope\":$scope,\"spans\":[")
                ofScope.forEachIndexed { i, encoded ->
                    if (i > 0) write(",")
                    out.write(encoded.span)
                }
                write("]}")
            }
            write("]}")
        }
        write("]}")
        return out.toByteArray()
    }

    private fun encode(span: SpanData): Encoded {
        val scope = span.instrumentationScopeInfo
        return Encoded(
            resource = obj("attributes" to attributes(span.resource.attributes)).toString(),
            scope = obj("name" to text(scope.name), "version" to scope.version?.let(::text)).toString(),
            span = obj(
                "traceId" to text(span.traceId),
                "spanId" to text(span.spanId),
                "parentSpanId" to span.parentSpanContext.takeIf { it.isValid }?.let { text(it.spanId) },
                "traceState" to span.spanContext.traceState.takeUnless { it.isEmpty }?.let { state ->
                    val pairs = mutableListOf<String>()
                    state.forEach { key, value -> pairs.add("$key=$value") }
                    text(pairs.joinToString(","))
                },
                "name" to text(span.name),
                "kind" to JsonPrimitive(kind(span.kind)),
                "startTimeUnixNano" to text(span.startEpochNanos.toString()),
                "endTimeUnixNano" to text(span.endEpochNanos.toString()),
                "attributes" to attributes(span.attributes),
                "events" to JsonArray(span.events.map {
                    obj(
                        "timeUnixNano" to text(it.epochNanos.toString()),
                        "name" to text(it.name),
                        "attributes" to attributes(it.attributes),
                    )
                }),
                "links" to JsonArray(span.links.map {
                    obj(
                        "traceId" to text(it.spanContext.traceId),
                        "spanId" to text(it.spanContext.spanId),
                        "attributes" to attributes(it.attributes),
                    )
                }),
                "status" to obj(
                    "code" to JsonPrimitive(
                        when (span.status.statusCode) {
                            StatusCode.OK -> 1
                            StatusCode.ERROR -> 2
                            else -> 0
                        }
                    ),
                    "message" to span.status.description.takeIf { it.isNotEmpty() }?.let(::text),
                ),
            ).toString().toByteArray(),
        )
    }

    private fun kind(kind: SpanKind) = when (kind) {
        SpanKind.INTERNAL -> 1
        SpanKind.SERVER -> 2
        SpanKind.CLIENT -> 3
        SpanKind.PRODUCER -> 4
        SpanKind.CONSUMER -> 5
    }

    private fun obj(vararg fields: Pair<String, JsonElement?>): JsonObject =
        JsonObject(buildMap { fields.forEach { (name, value) -> if (value != null) put(name, value) } })

    private fun text(value: String) = JsonPrimitive(value)

    private fun attributes(attributes: Attributes): JsonArray =
        JsonArray(attributes.asMap().map { (key, value) -> obj("key" to text(key.key), "value" to any(value)) })

    private fun any(value: Any): JsonObject = when (value) {
        is Boolean -> obj("boolValue" to JsonPrimitive(value))
        // 64-bit integers are strings in OTLP/JSON
        is Long, is Int -> if ((value as Number).toLong() in -MAX_EXACT..MAX_EXACT) {
            obj("intValue" to text(value.toString()))
        } else {
            // the server reads integers as JSON numbers: beyond this it would round them
            obj("stringValue" to text(value.toString()))
        }
        is Double -> obj("doubleValue" to if (value.isFinite()) JsonPrimitive(value) else text(value.toString()))
        is List<*> -> obj("arrayValue" to obj("values" to JsonArray(value.filterNotNull().map(::any))))
        else -> obj("stringValue" to text(value.toString()))
    }
}
