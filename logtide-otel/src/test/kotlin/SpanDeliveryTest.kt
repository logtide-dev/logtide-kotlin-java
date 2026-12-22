package dev.logtide.sdk.otel

import dev.logtide.sdk.testing.logtideServer
import dev.logtide.sdk.testing.checked
import dev.logtide.sdk.ActiveTraceContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The transport cases that apply to spans as to logs. */
class SpanDeliveryTest {

    private val server = logtideServer()
    private val bodies = CopyOnWriteArrayList<String>()
    private val accepted = CopyOnWriteArrayList<String>()

    @Volatile
    private var status: (String) -> Int = { 200 }

    @BeforeTest
    fun start() {
        server.dispatcher = checked(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                bodies.add(body)
                val code = status(body)
                if (code == 200) accepted.addAll(names(body))
                return MockResponse().setResponseCode(code)
            }
        })
        server.start()
    }

    @AfterTest
    fun stop() {
        ActiveTraceContext.reset()
        server.shutdown()
    }

    private fun spans(body: String) = Json.parseToJsonElement(body).jsonObject.getValue("resourceSpans").jsonArray
        .flatMap { it.jsonObject.getValue("scopeSpans").jsonArray }
        .flatMap { it.jsonObject.getValue("spans").jsonArray }
        .map { it.jsonObject }

    private fun names(body: String) = spans(body).map { it.getValue("name").jsonPrimitive.content }

    private fun provider() = LogTideOpenTelemetry.create(
        apiUrl = server.url("/").toString().removeSuffix("/"), apiKey = "lp_test", service = "t",
    )

    @Test
    fun `T15 spans survive an outage, in order, at most 1000 at a time`() {
        val provider = provider()
        status = { 503 }
        val tracer = provider.get("t")
        repeat(2500) { tracer.spanBuilder("s$it").startSpan().end() }
        Thread.sleep(1500)
        status = { 200 }
        assertTrue(provider.forceFlush().join(30, TimeUnit.SECONDS).isSuccess)

        assertEquals((0 until 2500).map { "s$it" }, accepted.toList())
        assertTrue(bodies.all { spans(it).size <= 1000 })
        provider.shutdown()
    }

    @Test
    fun `T15 one refused span is dropped alone`() {
        val provider = provider()
        status = { body -> if ("\"name\":\"s50\"" in body) 400 else 200 }
        val tracer = provider.get("t")
        repeat(99) { tracer.spanBuilder("s$it").startSpan().end() }
        provider.forceFlush().join(30, TimeUnit.SECONDS)

        assertEquals((0 until 99).filter { it != 50 }.map { "s$it" }, accepted.toList())
        assertEquals(1, LogTideOpenTelemetry.spanMetrics()!!.logsDropped)
        provider.shutdown()
    }

    @Test
    fun `T15 401 is one request and dropped`() {
        val provider = provider()
        status = { 401 }
        provider.get("t").spanBuilder("s").startSpan().end()
        provider.forceFlush().join(30, TimeUnit.SECONDS)
        assertEquals(1, bodies.size)
        provider.shutdown()
    }

    @Test
    @org.junit.jupiter.api.Timeout(90) // starts programs of its own
    fun `at exit logs and spans are sent at the same time, within one 10 second limit`() {
        val never = MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE)
        server.dispatcher = checked(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                bodies.add(request.path + " " + System.currentTimeMillis())
                return never
            }
        })
        val javaBin = java.io.File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(
            javaBin, "-cp", System.getProperty("java.class.path"), ExitWithBoth::class.java.name,
            server.url("/").toString().removeSuffix("/"),
        ).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS))
        val ended = System.currentTimeMillis()

        val sent = bodies.associate { it.substringBefore(' ') to it.substringAfter(' ').toLong() }
        assertEquals(setOf("/api/v1/ingest", "/v1/otlp/traces"), sent.keys)
        val apart = kotlin.math.abs(sent.getValue("/api/v1/ingest") - sent.getValue("/v1/otlp/traces"))
        assertTrue(apart < 3_000, "sent $apart ms apart")
        val exit = ended - sent.values.min()
        println("EXIT logs and spans ${apart} ms apart, process over ${exit} ms after the first request")
        assertTrue(exit < 13_000, "exit took $exit ms")
    }

    @Test
    fun `spans carry the host name, and integers a server cannot hold as text`() {
        val provider = LogTideOpenTelemetry.create(
            apiUrl = server.url("/").toString().removeSuffix("/"), apiKey = "lp_test", service = "t", hostname = "web-7",
        )
        provider.get("t").spanBuilder("s").setAttribute("big", 9_007_199_254_740_993L).startSpan().end()
        provider.forceFlush().join(30, TimeUnit.SECONDS)

        val body = bodies.single()
        assertTrue("""{"key":"host.name","value":{"stringValue":"web-7"}}""" in body, body)
        assertTrue("""{"key":"big","value":{"stringValue":"9007199254740993"}}""" in body, body)
        provider.shutdown()
    }

    @Test
    fun `a span is written as OTLP JSON`() {
        val provider = provider()
        val tracer = provider.get("scope-name")
        val parent = tracer.spanBuilder("parent").startSpan()
        parent.makeCurrent().use {
            val child = tracer.spanBuilder("child").setAttribute("n", 3L).setAttribute("flag", true).startSpan()
            child.recordException(IllegalStateException("boom"))
            child.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, "bad")
            child.end()
        }
        parent.end()
        provider.forceFlush().join(30, TimeUnit.SECONDS)

        val child = bodies.flatMap { spans(it) }.first { it.getValue("name").jsonPrimitive.content == "child" }
        assertEquals(parent.spanContext.spanId, child.getValue("parentSpanId").jsonPrimitive.content)
        assertEquals(parent.spanContext.traceId, child.getValue("traceId").jsonPrimitive.content)
        assertTrue(""""key":"n","value":{"intValue":"3"}""" in child.toString(), child.toString())
        assertTrue(""""key":"flag","value":{"boolValue":true}""" in child.toString())
        assertTrue("\"exception.message\"" in child.toString())
        assertEquals("2", child.getValue("status").jsonObject.getValue("code").jsonPrimitive.content)
        assertTrue("scope-name" in bodies.joinToString() && "service.name" in bodies.joinToString())
        provider.shutdown()
    }
}

/** One log and one span, then the program just ends. */
object ExitWithBoth {
    @JvmStatic
    fun main(args: Array<String>) {
        val client = dev.logtide.sdk.LogTideClient(dev.logtide.sdk.models.LogTideClientOptions(args[0], "k"))
        val provider = LogTideOpenTelemetry.create(apiUrl = args[0], apiKey = "k", service = "t")
        client.info("svc", "m")
        provider.get("t").spanBuilder("s").startSpan().end()
    }
}
