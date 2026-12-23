import dev.logtide.sdk.testing.logtideServer
import dev.logtide.sdk.ActiveTraceContext
import dev.logtide.sdk.models.LogEntry
import dev.logtide.sdk.ktor.LogTidePlugin
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import kotlinx.coroutines.delay
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The plugin with the OpenTelemetry preset: one trace for logs and spans. */
class LogTidePluginTracingTest {

    private val collector = SpanCollector()
    private val logs = CopyOnWriteArrayList<LogEntry>()
    private lateinit var ingest: MockWebServer

    @BeforeEach
    fun setup() {
        ingest = logtideServer().also { it.start() }
        testProvider(collector)
    }

    @AfterEach
    fun teardown() {
        ActiveTraceContext.reset()
        ingest.shutdown()
    }

    private fun Application.setup() {
        install(LogTidePlugin) {
            logtideClientOptions(ingest.url("/").toString(), "k") {
                flushInterval = 60.seconds
                beforeSend = { logs.add(it); null }
            }
            serviceName = "svc"
        }
        routing {
            route("/api") {
                get("/users/{id}") {
                    call.application.log.info("in handler")
                    // a suspension that may resume on another thread
                    delay(5)
                    val client = call.application.attributes[dev.logtide.sdk.ktor.LogTideClientKey]
                    client.info("svc", "handled")
                    call.respondText("ok")
                }
                get("/boom") { error("kaput") }
            }
        }
    }

    @Test
    fun `a root server span named by the route template shares ids with the logs`() = testApplication {
        application { setup() }
        client.get("/api/users/7?token=secret")
        val span = collector.spans.single()
        assertEquals("GET /api/users/{id}", span.name)
        assertEquals(SpanKind.SERVER, span.kind)
        assertTrue(!span.parentSpanContext.isValid)
        assertEquals("/api/users/{id}", span.attributes.get(AttributeKey.stringKey("http.route")))
        assertEquals("/api/users/7", span.attributes.get(AttributeKey.stringKey("http.target")))
        assertEquals(200L, span.attributes.get(AttributeKey.longKey("http.status_code")))
        assertTrue(logs.size >= 3, "request, handler and response logs expected, got ${logs.size}")
        logs.forEach {
            assertEquals(span.traceId, it.traceId)
            assertEquals(span.spanId, it.spanId)
        }
    }

    @Test
    fun `an unmatched route is named by the method only`() = testApplication {
        application { setup() }
        client.get("/nothing/here/123")
        assertEquals("GET", collector.spans.single().name)
    }

    @Test
    fun `an inbound traceparent is the parent and an unsampled one exports nothing`() = testApplication {
        application { setup() }
        client.get("/api/users/1") {
            header("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
        }
        val span = collector.spans.single()
        assertEquals("00f067aa0ba902b7", span.parentSpanId)
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", span.traceId)

        collector.spans.clear()
        logs.clear()
        client.get("/api/users/1") {
            header("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4737-00f067aa0ba902b7-00")
        }
        assertTrue(collector.spans.isEmpty())
        assertTrue(logs.isNotEmpty())
        logs.forEach { assertEquals("4bf92f3577b34da6a3ce929d0e0e4737", it.traceId) }
    }

    @Test
    fun `an unhandled exception is recorded on the span`() = testApplication {
        // answers 500 the way a real engine does (the test host would just rethrow)
        application { statusPages(HttpStatusCode.InternalServerError) }
        client.get("/api/boom")
        val span = collector.spans.single()
        assertEquals("GET /api/boom", span.name)
        assertEquals(StatusCode.ERROR, span.status.statusCode)
        val event = span.events.single { it.name == "exception" }
        assertEquals("kaput", event.attributes.get(AttributeKey.stringKey("exception.message")))
        assertNotNull(event.attributes.get(AttributeKey.stringKey("exception.stacktrace")))
    }

    @Test
    fun `without the preset no span is created`() = testApplication {
        ActiveTraceContext.reset()
        application { setup() }
        client.get("/api/users/7") {
            header("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
        }
        assertTrue(collector.spans.isEmpty())
        // beforeSend runs before the client-level trace id is applied, so check the
        // log written from the handler, which gets its trace id from the scope
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", logs.single { it.message == "handled" }.traceId)
    }

    // ---- StatusPages answers: the final status decides ----

    class Gone : RuntimeException("gone")

    private fun Application.statusPages(mapped: HttpStatusCode, slow: Boolean = false) {
        install(io.ktor.server.plugins.statuspages.StatusPages) {
            exception<Throwable> { call, cause ->
                if (slow) delay(60)
                call.respondText("mapped ${cause.message}", status = mapped)
            }
        }
        setup()
        routing {
            get("/gone") { delay(60); throw Gone() }
            get("/bad") { throw io.ktor.server.plugins.BadRequestException("bad input") }
            get("/missing") { throw io.ktor.server.plugins.NotFoundException("nothing") }
        }
    }

    private fun status(span: io.opentelemetry.sdk.trace.data.SpanData) =
        span.attributes.get(AttributeKey.longKey("http.status_code"))

    @Test
    fun `an exception that StatusPages maps to 404 is not an error and the span waits for the answer`() = testApplication {
        application { statusPages(HttpStatusCode.NotFound, slow = true) }
        assertEquals(HttpStatusCode.NotFound, client.get("/gone").status)
        val span = collector.spans.single()
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        assertEquals(404L, status(span))
        assertEquals(1, span.events.count { it.name == "exception" })
        val ms = (span.endEpochNanos - span.startEpochNanos) / 1_000_000
        assertTrue(ms >= 115, "duration must include the handler and the StatusPages answer, got $ms ms")
        assertTrue(logs.any { it.message == "Response sent" })
    }

    @Test
    fun `BadRequestException and NotFoundException answered by StatusPages as 400 and 404 are not errors`() = testApplication {
        application {
            install(io.ktor.server.plugins.statuspages.StatusPages) {
                exception<io.ktor.server.plugins.BadRequestException> { call, _ -> call.respond(HttpStatusCode.BadRequest) }
                exception<io.ktor.server.plugins.NotFoundException> { call, _ -> call.respond(HttpStatusCode.NotFound) }
            }
            setup()
            routing {
                get("/bad") { throw io.ktor.server.plugins.BadRequestException("bad input") }
                get("/missing") { throw io.ktor.server.plugins.NotFoundException("nothing") }
            }
        }
        client.get("/bad")
        client.get("/missing")
        val (a, b) = collector.spans.toList()
        assertEquals(400L, status(a))
        assertEquals(404L, status(b))
        collector.spans.forEach { assertEquals(StatusCode.UNSET, it.status.statusCode) }
    }

    @Test
    fun `an exception StatusPages maps to 500 is an error with its message`() = testApplication {
        application { statusPages(HttpStatusCode.InternalServerError) }
        client.get("/gone")
        val span = collector.spans.single()
        assertEquals(StatusCode.ERROR, span.status.statusCode)
        assertEquals("gone", span.status.description)
        assertEquals(500L, status(span))
    }

    @Test
    fun `a handler that suspends does not leave its span on the thread for the next request`() = testApplication {
        application { setup() }
        repeat(4) { client.get("/api/users/$it") } // the handler delays, so it resumes on another thread
        val starts = logs.filter { it.message == "Request received" }.map { it.traceId }
        assertEquals(4, starts.toSet().size, "every request needs its own trace, got $starts")
        assertEquals(4, collector.spans.size)
        collector.spans.forEach { assertTrue(!it.parentSpanContext.isValid) }
        assertEquals(null, ActiveTraceContext.current())
    }
}
