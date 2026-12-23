package dev.logtide.sdk.ai

import dev.logtide.sdk.ActiveTraceContext
import dev.logtide.sdk.ScopeContext
import dev.logtide.sdk.otel.LogTideOpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertEquals

class Exported : SpanExporter {
    val spans = ConcurrentLinkedQueue<SpanData>()
    override fun export(batch: MutableCollection<SpanData>): CompletableResultCode {
        spans.addAll(batch)
        return CompletableResultCode.ofSuccess()
    }
    override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
    override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
}

/** An initialised SDK with spans kept in memory, and a fake provider on a local port. */
abstract class AiTest {
    val exported = Exported()
    val server = MockWebServer() // provider fake
    val requests = ConcurrentLinkedQueue<String>()
    @Volatile
    var answer: (RecordedRequest, String) -> MockResponse = { _, _ -> MockResponse().setResponseCode(500) }
    private lateinit var provider: SdkTracerProvider

    // the fake server listens on IPv4 only, and `localhost` may resolve to `::1` first
    val url: String get() = "http://127.0.0.1:${server.port}"

    @BeforeTest
    fun startSdk() {
        ScopeContext.clear()
        provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exported)).build()
        LogTideOpenTelemetry.install(provider)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                requests.add(body)
                return answer(request, body)
            }
        }
        server.start()
    }

    @AfterTest
    fun stopSdk() {
        ActiveTraceContext.reset()
        provider.close()
        server.shutdown()
    }

    /** The exported spans, once there are [count] of them and no more arrive. */
    fun spans(count: Int = 1): List<SpanData> {
        val deadline = System.currentTimeMillis() + 5_000
        while (exported.spans.size < count && System.currentTimeMillis() < deadline) Thread.sleep(10)
        Thread.sleep(50)
        assertEquals(count, exported.spans.size, "spans: ${exported.spans.map { it.name }}")
        return exported.spans.toList()
    }

    fun span(): SpanData = spans(1).single()
}

fun SpanData.string(name: String): String? = attributes.get(AttributeKey.stringKey(name))

fun SpanData.long(name: String): Long? = attributes.get(AttributeKey.longKey(name))

fun SpanData.strings(name: String): List<String>? = attributes.get(AttributeKey.stringArrayKey(name))

/** Everything a span would carry to the server, as one text. */
fun SpanData.dump(): String =
    listOf(name, attributes.toString(), events.map { it.name + it.attributes }, status.description).toString()

fun json(body: String, code: Int = 200): MockResponse =
    MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

fun sse(body: String): MockResponse =
    MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(body, 64)
