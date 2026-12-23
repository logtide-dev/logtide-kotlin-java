package dev.logtide.sdk.transport

import dev.logtide.sdk.testing.logtideServer
import dev.logtide.sdk.testing.checked
import dev.logtide.sdk.LogTideClient
import dev.logtide.sdk.enums.CircuitState
import dev.logtide.sdk.models.LogTideClientOptions
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.GzipSource
import okio.buffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The cases of the transport contract, through the log client, against a server that can misbehave. */
class TransportTest {

    private val server = logtideServer()
    private val bodies = CopyOnWriteArrayList<String>()
    private val accepted = CopyOnWriteArrayList<Int>()
    private val concurrent = AtomicInteger()
    private var mostConcurrent = 0

    @Volatile
    private var answer: (body: String) -> MockResponse = { MockResponse() }
    private val clients = mutableListOf<LogTideClient>()

    @BeforeTest
    fun start() {
        server.dispatcher = checked(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                mostConcurrent = maxOf(mostConcurrent, concurrent.incrementAndGet())
                try {
                    val body = if (request.getHeader("Content-Encoding") == "gzip") {
                        GzipSource(request.body).buffer().readUtf8()
                    } else {
                        request.body.readUtf8()
                    }
                    bodies.add(body)
                    val response = answer(body)
                    if (response.status.contains(" 200 ") && response.socketPolicy != SocketPolicy.NO_RESPONSE) accepted.addAll(ids(body))
                    return response
                } finally {
                    concurrent.decrementAndGet()
                }
            }
        })
        server.start()
    }

    @AfterTest
    fun stop() {
        answer = { MockResponse() }
        runBlocking { clients.forEach { it.close() } }
        server.shutdown()
    }

    private fun client(configure: LogTideClientOptions.() -> Unit = {}): LogTideClient {
        val options = LogTideClientOptions(
            apiUrl = server.url("/").toString().removeSuffix("/"),
            apiKey = "k",
            flushInterval = 60.seconds,
            retryDelay = 20.milliseconds,
            circuitBreakerReset = 100.milliseconds,
        ).apply(configure)
        return LogTideClient(options).also { clients.add(it) }
    }

    private fun ids(body: String) = Regex("\"message\":\"m(\\d+)\"").findAll(body).map { it.groupValues[1].toInt() }.toList()

    private fun LogTideClient.send(count: Int, from: Int = 0) =
        (from until from + count).forEach { info("svc", "m$it") }

    private fun LogTideClient.flushed() = runBlocking { flush(20.seconds) }

    private val down: (String) -> MockResponse = { MockResponse().setResponseCode(503) }

    @Test
    fun `T01 T03 nothing is lost while the server is down, in order, at most 1000 at a time`() {
        val client = client { batchSize = 1000 }
        answer = down
        client.send(3500)
        Thread.sleep(600)
        answer = { MockResponse() }
        assertTrue(client.flushed())

        assertEquals((0 until 3500).toList(), accepted.toList())
        assertTrue(bodies.all { ids(it).size <= 1000 })
        assertEquals(1, mostConcurrent)
        assertEquals(0, client.getMetrics().logsDropped)
        assertEquals(3500, client.getMetrics().logsSent)
        assertTrue(client.getMetrics().circuitBreakerTrips >= 1)
    }

    @Test
    fun `T02 no body is over maxBatchBytes`() {
        val client = client { maxBatchBytes = 20_000; batchSize = 1000 }
        repeat(100) { client.info("svc", "m$it", mapOf("pad" to "x".repeat(1000))) }
        assertTrue(client.flushed())
        assertEquals(100, accepted.size)
        assertTrue(bodies.size > 4)
        assertTrue(bodies.all { it.toByteArray().size <= 20_000 }, bodies.map { it.length }.toString())
    }

    @Test
    fun `T04 a full buffer drops the oldest, by count and by bytes`() {
        answer = down
        val byCount = client { maxBufferSize = 100; batchSize = 1000 }
        byCount.send(150)
        answer = { MockResponse() }
        byCount.flushed()
        assertEquals((50 until 150).toList(), accepted.toList())
        assertEquals(50, byCount.getMetrics().logsDropped)

        accepted.clear()
        val byBytes = client { maxBufferBytes = 10_000; batchSize = 1000 }
        byBytes.send(200)
        byBytes.flushed()
        assertEquals(199, accepted.last())
        assertEquals(200, accepted.size + byBytes.getMetrics().logsDropped.toInt())
        assertTrue(accepted.size < 100)
    }

    @Test
    fun `T05 one refused entry is dropped alone, with 400 and with 413`() {
        for (code in listOf(400, 413)) {
            accepted.clear()
            bodies.clear()
            answer = { body -> MockResponse().setResponseCode(if ("\"message\":\"m500\"" in body) code else 200) }
            val client = client { batchSize = 1000 }
            client.send(1000)
            client.flushed()
            assertEquals((0 until 1000).filter { it != 500 }, accepted.toList())
            assertEquals(1, client.getMetrics().logsDropped)
            assertTrue(bodies.size < 30, "${bodies.size}")
            assertEquals(CircuitState.CLOSED, client.getCircuitBreakerState())
        }
    }

    @Test
    fun `T06 a server that refuses everything costs a bounded number of requests`() {
        answer = { MockResponse().setResponseCode(400) }
        val client = client()
        client.send(1000)
        client.flushed()
        // at the default batch size: two batches split in full, then one request each
        assertTrue(bodies.size < 300, "${bodies.size}")
        assertEquals(1000, client.getMetrics().logsDropped)
    }

    @Test
    fun `T07 401 is one request and the batch is dropped`() {
        answer = { MockResponse().setResponseCode(401) }
        val client = client()
        client.send(5)
        client.flushed()
        Thread.sleep(200)
        assertEquals(1, bodies.size)
        assertEquals(5, client.getMetrics().logsDropped)
    }

    @Test
    fun `T09 503 sends the same batch again`() {
        var attempts = 0
        answer = { MockResponse().setResponseCode(if (attempts++ == 0) 503 else 200) }
        val client = client()
        client.send(3)
        assertTrue(client.flushed())
        assertEquals(2, bodies.size)
        assertEquals(bodies[0], bodies[1])
        assertEquals(1, client.getMetrics().retries)
    }

    @Test
    fun `T10 a server that never answers is left at the timeout and tried again`() {
        var attempts = 0
        answer = {
            if (attempts++ == 0) MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) else MockResponse()
        }
        val client = client { requestTimeout = 500.milliseconds }
        client.send(3)
        assertTrue(client.flushed())
        assertEquals(listOf(0, 1, 2), accepted.toList())
    }

    @Test
    fun `T11 a value that cannot be serialised costs neither the batch nor the caller`() {
        val client = client()
        val cycle = HashMap<String, Any>()
        cycle["self"] = cycle
        val unreadable = object {
            override fun toString(): String = error("no")
        }
        client.info("svc", "m0")
        client.info("svc", "m1", mapOf("cycle" to cycle, "bad" to unreadable, "big" to java.math.BigInteger.TEN.pow(40)))
        client.info("svc", "m2")
        assertTrue(client.flushed())

        assertEquals(listOf(0, 1, 2), accepted.toList())
        val body = bodies.joinToString()
        assertTrue("[circular]" in body && "[unreadable]" in body, body)
        assertTrue("\"1" + "0".repeat(40) + "\"" in body, body)
    }

    @Test
    fun `an entry over 100 KiB is trimmed, not dropped`() {
        val client = client()
        client.info("svc", "m0", mapOf("huge" to "x".repeat(300_000), "small" to "kept"))
        assertTrue(client.flushed())
        assertEquals(listOf(0), accepted.toList())
        assertTrue(bodies.single().length < 110_000)
        assertTrue("\"_truncated\":true" in bodies.single() && "\"small\":\"kept\"" in bodies.single())
    }

    @Test
    fun `T12 flush and close return in time while the server is down`() {
        answer = down
        val client = client { flushTimeout = 1.seconds; retryDelay = 1.seconds }
        client.send(5)
        var start = System.currentTimeMillis()
        assertFalse(runBlocking { client.flush(1.seconds) })
        assertTrue(System.currentTimeMillis() - start < 2500)
        start = System.currentTimeMillis()
        runBlocking { client.close() }
        assertTrue(System.currentTimeMillis() - start < 2500)
        assertEquals(5, client.getMetrics().logsDropped)
    }

    @Test
    fun `T13 close delivers when the server is back and the breaker still open`() {
        answer = down
        val client = client { circuitBreakerReset = 60.seconds; circuitBreakerThreshold = 1; batchSize = 3 }
        client.send(3)
        val deadline = System.currentTimeMillis() + 10_000
        while (client.getCircuitBreakerState() != CircuitState.OPEN) {
            assertTrue(System.currentTimeMillis() < deadline, "the breaker never opened")
            Thread.sleep(10)
        }
        answer = { MockResponse() }
        runBlocking { client.close() }
        assertEquals(listOf(0, 1, 2), accepted.toList())
    }

    @Test
    fun `T16 after close nothing is sent and the log is counted`() {
        val client = client()
        runBlocking { client.close() }
        runBlocking { client.close() }
        client.send(2)
        Thread.sleep(100)
        assertEquals(0, bodies.size)
        assertEquals(2, client.getMetrics().logsDropped)
    }

    @Test
    fun `a cancelled coroutine does not lose the batch it was waiting for`() = runBlocking {
        answer = down
        val client = client()
        client.send(3)
        kotlinx.coroutines.withTimeoutOrNull(200) { client.flush(10.seconds) }
        answer = { MockResponse() }
        assertTrue(client.flush(10.seconds))
        assertEquals(listOf(0, 1, 2), accepted.toList())
    }

    @Test
    fun `the timer sends without a flush`() {
        val client = client { flushInterval = 100.milliseconds }
        client.send(3)
        Thread.sleep(500)
        assertEquals(listOf(0, 1, 2), accepted.toList())
    }

    @Test
    @org.junit.jupiter.api.Timeout(90) // starts programs of its own
    fun `a program that only logs and ends still delivers, and ends soon when the server is down`() {
        fun run(): Long {
            val javaBin = java.io.File(System.getProperty("java.home"), "bin/java").path
            val start = System.currentTimeMillis()
            val process = ProcessBuilder(
                javaBin, "-cp", System.getProperty("java.class.path"), ShortLived::class.java.name,
                server.url("/").toString().removeSuffix("/"),
            ).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            assertTrue(process.waitFor(40, java.util.concurrent.TimeUnit.SECONDS))
            return System.currentTimeMillis() - start
        }
        run()
        assertEquals(listOf(0, 1, 2), accepted.toList())

        answer = down
        assertTrue(run() < 20_000, "the exit waits for the flush timeout at most")
    }

    @Test
    fun `capture from many threads while flushing loses nothing and never deadlocks`() {
        val client = client { batchSize = 50 }
        val threads = (0 until 8).map { t ->
            Thread { client.send(250, t * 250) }.apply { start() }
        }
        repeat(5) { runBlocking { client.flush(5.seconds) } }
        threads.forEach { it.join() }
        assertTrue(client.flushed())
        assertEquals((0 until 2000).toList(), accepted.toList().sorted())
        assertEquals(1, mostConcurrent)
    }

    @Test
    fun `log bodies are never compressed, the server does not decompress them`() {
        val client = client { batchSize = 1000 }
        repeat(30) { client.info("svc", "m$it", mapOf("pad" to "x".repeat(90_000))) }
        assertTrue(client.flushed())
        assertEquals(30, accepted.size)
        assertTrue((0 until server.requestCount).none { server.takeRequest().getHeader("Content-Encoding") != null })
    }
}

/** Logs three entries and returns: no flush, no close. */
object ShortLived {
    @JvmStatic
    fun main(args: Array<String>) {
        val client = LogTideClient(LogTideClientOptions(args[0], "k", flushInterval = 60.seconds, flushTimeout = 3.seconds))
        repeat(3) { client.info("svc", "m$it") }
    }
}
