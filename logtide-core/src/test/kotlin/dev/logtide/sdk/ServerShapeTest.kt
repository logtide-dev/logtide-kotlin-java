package dev.logtide.sdk

import dev.logtide.sdk.enums.LogLevel
import dev.logtide.sdk.models.LogEntry
import dev.logtide.sdk.models.LogTideClientOptions
import dev.logtide.sdk.testing.logtideServer
import dev.logtide.sdk.transport.Delivery
import dev.logtide.sdk.transport.DeliveryOptions
import dev.logtide.sdk.transport.IngestHttp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What the SDK sends, against the rules of the real server (see `test-support`). */
class ServerShapeTest {

    private val server = logtideServer()
    private lateinit var client: LogTideClient

    @BeforeTest
    fun start() {
        ScopeContext.clear()
        ActiveTraceContext.reset()
        server.start()
        repeat(5) { server.enqueue(MockResponse()) }
        client = client(hostname = "web-7")
    }

    private fun client(hostname: String?) = LogTideClient(
        LogTideClientOptions(
            server.url("/").toString().removeSuffix("/"), "k", flushInterval = 60.seconds, hostname = hostname,
        )
    )

    @AfterTest
    fun stop() {
        runBlocking { client.close() }
        server.shutdown()
        ScopeContext.clear()
    }

    private fun sent(): List<JsonObject> {
        runBlocking { client.flush() }
        val body = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
        return Json.parseToJsonElement(body).jsonObject.getValue("logs").jsonArray.map { it.jsonObject }
    }

    private fun JsonObject.text(name: String) = get(name)?.jsonPrimitive?.content

    private fun JsonObject.metadata() = getValue("metadata").jsonObject

    @Test
    fun `a plain log has no field for what it does not have`() {
        client.info("svc", "plain")
        val entry = sent().single()
        // outside a span there is no trace id to send, and none is made up
        assertEquals(setOf("service", "level", "message", "time", "metadata", "hostname"), entry.keys)
    }

    @Test
    fun `a null the caller put inside metadata stays`() {
        @Suppress("UNCHECKED_CAST")
        val metadata = mapOf("top" to null, "nested" to mapOf("inner" to null), "list" to listOf(1, null)) as Map<String, Any>
        client.info("svc", "with nulls", metadata)
        val sent = sent().single().metadata()
        assertEquals(JsonNull, sent["top"])
        assertEquals(JsonNull, sent.getValue("nested").jsonObject["inner"])
        assertEquals("[1,null]", sent.getValue("list").toString())
    }

    @Test
    fun `an empty message and a long or empty service are made acceptable`() {
        client.info("svc", "")
        client.info("s".repeat(150), "long service")
        client.info("", "no service")
        val (empty, long, none) = sent()
        assertEquals("(empty message)", empty.text("message"))
        assertEquals("s".repeat(100), long.text("service"))
        assertEquals("unknown", none.text("service"))
    }

    @Test
    fun `a session or span id the server refuses moves to the metadata`() {
        ScopeContext.current().setSessionId("sess-123")
        client.log(LogEntry("svc", LogLevel.INFO, "bad ids", spanId = "not-a-span"))
        client.log(LogEntry("svc", LogLevel.INFO, "upper", spanId = "00F067AA0BA902B7",
            sessionId = "6F1C2B8E-1D3A-4C55-9E10-2B7A1F0C9D44"))
        val (bad, upper) = sent()
        assertNull(bad["span_id"])
        assertNull(bad["session_id"])
        assertEquals("not-a-span", bad.metadata().text("span_id"))
        assertEquals("sess-123", bad.metadata().text("session_id"))
        assertEquals("00f067aa0ba902b7", upper.text("span_id"))
        assertEquals("6F1C2B8E-1D3A-4C55-9E10-2B7A1F0C9D44", upper.text("session_id"))
    }

    @Test
    fun `a time with an offset or without a zone is written in UTC`() {
        client.log(LogEntry("svc", LogLevel.INFO, "offset", time = "2026-01-01T10:00:00+01:00"))
        client.log(LogEntry("svc", LogLevel.INFO, "no zone", time = "2026-01-01T10:00:00"))
        client.log(LogEntry("svc", LogLevel.INFO, "rubbish", time = "yesterday"))
        val (offset, local, rubbish) = sent()
        assertEquals("2026-01-01T09:00:00Z", offset.text("time"))
        assertEquals(
            java.time.LocalDateTime.parse("2026-01-01T10:00:00").atZone(java.time.ZoneId.systemDefault())
                .toInstant().toString(),
            local.text("time"),
        )
        assertEquals("yesterday", rubbish.metadata().text("time"))
    }

    @Test
    fun `the host name is sent, can be chosen and can be left out`() {
        client.info("svc", "named")
        val named = sent().single()
        assertEquals("web-7", named.text("hostname"))
        // the log route drops the top level field today, so it travels in the metadata too
        assertEquals("web-7", named.metadata().text("hostname"))

        for (option in listOf(null, "")) {
            runBlocking { client.close() }
            client = client(option)
            client.info("svc", "other")
            val entry = sent().single()
            if (option == null) {
                assertEquals(java.net.InetAddress.getLocalHost().hostName.isNotBlank(), entry["hostname"] != null)
            } else {
                assertNull(entry["hostname"])
                assertNull(entry.metadata()["hostname"])
            }
        }
    }

    @Test
    fun `map keys that are not strings, bytes and large integers keep their value`() {
        client.info(
            "svc", "values",
            mapOf(
                "byNumber" to mapOf(1 to "one", true to "yes"),
                "bytes" to byteArrayOf(1, 2, 3),
                "numbers" to intArrayOf(4, 5),
                "big" to 9_007_199_254_740_993L,
                "negative" to Long.MIN_VALUE,
                "safe" to 9_007_199_254_740_991L,
            )
        )
        val metadata = sent().single().metadata()
        assertEquals("""{"1":"one","true":"yes"}""", metadata["byNumber"].toString())
        assertEquals("[binary, 3 bytes]", metadata.text("bytes"))
        assertEquals("[4,5]", metadata["numbers"].toString())
        assertEquals("\"9007199254740993\"", metadata["big"].toString())
        assertEquals("\"-9223372036854775808\"", metadata["negative"].toString())
        assertEquals("9007199254740991", metadata["safe"].toString())
    }

    @Test
    fun `a very long value is cut to about 10 KiB`() {
        client.info("svc", "long", mapOf("text" to "x".repeat(200_000), "nested" to mapOf("deep" to "y".repeat(200_000))))
        val metadata = sent().single().metadata()
        assertEquals(10_243, metadata.text("text")!!.length)
        assertEquals(10_243, metadata.getValue("nested").jsonObject.text("deep")!!.length)
        assertEquals("true", metadata.text("_truncated"))
    }

    private fun throwing(): Nothing = error("boom")

    private fun deep(calls: Int): Nothing = if (calls == 0) throwing() else deep(calls - 1)

    private fun failure(): IllegalStateException = try {
        deep(200)
    } catch (e: IllegalStateException) {
        e
    }

    private fun JsonObject.functions() = getValue("exception").jsonObject.getValue("stacktrace").jsonArray
        .map { it.jsonObject.text("function")!! }

    @Test
    fun `the throwing line is the first frame, and the innermost 100 are kept`() {
        client.error("svc", "failed", failure())
        val functions = sent().single().metadata().functions()
        assertEquals(100, functions.size)
        assertTrue(functions[0].endsWith(".throwing"), functions.take(3).toString())
        assertTrue(functions[1].endsWith(".deep"), functions.take(3).toString())
    }

    @Test
    fun `an entry trimmed for size keeps its stack from the throwing line`() {
        val metadata = client.metadataOrErrorToMap(failure())!! + (1..200).associate { "k$it" to "x".repeat(2_000) }
        client.log(LogEntry("svc", LogLevel.ERROR, "failed", metadata = metadata))
        val sent = sent().single().metadata()
        assertEquals("true", sent.text("_truncated"))
        assertTrue(sent.functions()[0].endsWith(".throwing"), sent.functions().take(3).toString())
        assertEquals(100, sent.functions().size)
    }

    /** The messages of an exception and of its causes, as sent. */
    private fun JsonObject.chain(): List<String> =
        generateSequence(getValue("exception").jsonObject) { it["cause"]?.jsonObject }
            .map { it.text("message")!! }
            .toList()

    @Test
    fun `a chain of causes stops at 10 levels`() {
        var error = IllegalStateException("e0")
        for (i in 1..15) error = IllegalStateException("e$i", error)
        client.error("svc", "failed", error)
        assertEquals((15 downTo 5).map { "e$it" }, sent().single().metadata().chain())
    }

    private fun chained(calls: Int, levels: Int): IllegalStateException =
        if (calls > 0) {
            chained(calls - 1, levels)
        } else {
            var error = IllegalStateException("e0")
            for (i in 1..levels) error = IllegalStateException("e$i", error)
            error
        }

    @Test
    fun `an entry too large with its causes loses outer frames, not causes`() {
        client.error("svc", "failed", chained(calls = 150, levels = 15))
        val sent = sent().single().metadata()
        assertEquals((15 downTo 5).map { "e$it" }, sent.chain())
        assertEquals("true", sent.text("_truncated"))
        generateSequence(sent.getValue("exception").jsonObject) { it["cause"]?.jsonObject }.forEach { level ->
            val functions = level.getValue("stacktrace").jsonArray.map { it.jsonObject.text("function")!! }
            assertTrue(functions.size in 10..99 && functions[0].endsWith(".chained"), functions.take(3).toString())
        }
    }

    @Test
    fun `a chain of causes that loops is followed once`() {
        val first = IllegalStateException("first")
        val second = IllegalStateException("second", first)
        first.initCause(second)
        client.error("svc", "failed", second)
        assertEquals(listOf("second", "first"), sent().single().metadata().chain())
    }

    @Test
    fun `a refused batch is warned about once, with the reason of the server`() {
        val warnings = mutableListOf<String>()
        val refusing = okhttp3.mockwebserver.MockWebServer() // provider fake
        refusing.start()
        repeat(10) {
            refusing.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"logs.0.span_id: expected string"}"""))
        }
        val http = IngestHttp(refusing.url("/api/v1/ingest").toString(), "k", compress = false)
        val delivery = Delivery<ByteArray>(
            options = DeliveryOptions(),
            send = { http.post("""{"logs":[]}""".toByteArray()) },
            sizeOf = { it.size },
            background = false,
            onWarning = { warnings.add(it) },
        )
        repeat(3) {
            delivery.add(ByteArray(1))
            delivery.flush(5_000)
        }
        refusing.shutdown()
        assertEquals(1, warnings.size, "$warnings")
        assertTrue("400" in warnings.single() && "logs.0.span_id: expected string" in warnings.single())
    }
}
