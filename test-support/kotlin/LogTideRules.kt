package dev.logtide.sdk.testing

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.RecordedRequest
import okio.GzipSource
import okio.buffer
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * What a LogTide server (1.9.3) accepts, so that a fake one refuses what the
 * real one would. A body it would not take is answered 400 and fails the test
 * that sent it, whatever the test was about.
 */
object LogTideRules {

    val violations = ConcurrentLinkedQueue<String>()

    private val LEVELS = setOf("debug", "info", "warn", "error", "critical")
    private val TIME = Regex("""(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?)Z""")
    private val SPAN_ID = Regex("[a-fA-F0-9]{16}")
    private val TRACE_ID = Regex("[a-fA-F0-9]{32}")
    private val GUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val DIGITS = Regex("\\d+")

    /** The answer of the server when it refuses [request], or null when it would take it. */
    fun refusal(request: RecordedRequest): MockResponse? {
        val path = request.path.orEmpty().substringBefore('?')
        val logs = path.endsWith("/api/v1/ingest")
        if (request.method != "POST" || !(logs || path.endsWith("/v1/otlp/traces"))) return null
        val problems = mutableListOf<String>()
        try {
            val raw = request.body.clone()
            val gzip = request.getHeader("Content-Encoding") == "gzip"
            // the log route parses the bytes as they are; only the OTLP routes decompress
            if (logs && gzip) problems.add("the log route does not decompress gzip")
            val text = if (gzip) GzipSource(raw).buffer().readUtf8() else raw.readUtf8()
            val body = Json.parseToJsonElement(text)
            if (logs) logs(body, problems) else traces(body, problems)
        } catch (e: Exception) {
            problems.add("not a readable body: ${e.message}")
        }
        if (problems.isEmpty()) return null
        val reason = problems.take(5).joinToString("; ")
        violations.add("$path: $reason")
        return MockResponse().setResponseCode(400)
            .setBody(JsonObject(mapOf("error" to JsonPrimitive("Validation error: $reason"))).toString())
    }

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun logs(body: JsonElement, problems: MutableList<String>) {
        val logs = (body as? JsonObject)?.get("logs") as? JsonArray
        if (logs == null || logs.size !in 1..1000) {
            problems.add("logs must hold 1 to 1000 entries, not ${logs?.size}")
            return
        }
        logs.forEachIndexed { index, element ->
            val entry = element as? JsonObject
            if (entry == null) {
                problems.add("logs[$index] is not an object")
                return@forEachIndexed
            }
            fun check(name: String, required: Boolean, valid: (JsonElement) -> Boolean) {
                val value = entry[name]
                // absent is one thing, null another: no field of an entry takes null
                if (value == null) {
                    if (required) problems.add("logs[$index].$name is missing")
                } else if (value == JsonNull || !valid(value)) {
                    problems.add("logs[$index].$name is refused: ${value.toString().take(60)}")
                }
            }
            check("time", false) { value -> value.text()?.let(::isTime) == true }
            check("service", true) { value -> value.text()?.length in 1..100 }
            check("level", true) { value -> value.text() in LEVELS }
            check("message", true) { value -> !value.text().isNullOrEmpty() }
            check("metadata", false) { value -> value is JsonObject }
            check("trace_id", false) { value -> value.text() != null }
            check("span_id", false) { value -> value.text()?.let(SPAN_ID::matches) == true }
            check("session_id", false) { value -> value.text()?.let(GUID::matches) == true }
            check("hostname", false) { value -> value.text()?.length in 1..255 }
        }
    }

    private fun isTime(value: String): Boolean {
        val match = TIME.matchEntire(value) ?: return false
        return runCatching { LocalDateTime.parse(match.groupValues[1]) }.isSuccess
    }

    private fun traces(body: JsonElement, problems: MutableList<String>) {
        nulls(body, "body", problems)
        val resources = (body as? JsonObject)?.get("resourceSpans") as? JsonArray
        if (resources == null || resources.isEmpty()) {
            problems.add("resourceSpans is missing or empty")
            return
        }
        val spans = resources.flatMap { resource ->
            attributes((resource as JsonObject)["resource"].let { it as? JsonObject }?.get("attributes"), problems)
            (resource["scopeSpans"] as JsonArray).flatMap { (it as JsonObject)["spans"] as JsonArray }
        }
        if (spans.isEmpty()) problems.add("no spans")
        spans.forEach { element ->
            val span = element as JsonObject
            fun id(name: String, pattern: Regex, required: Boolean) {
                val value = span[name]
                if (value == null) {
                    if (required) problems.add("span.$name is missing")
                    return
                }
                val text = value.text()
                // a span with a bad or all zero id is silently thrown away
                if (text == null || !pattern.matches(text) || text.all { it == '0' }) {
                    problems.add("span.$name is refused: $value")
                }
            }
            id("traceId", TRACE_ID, true)
            id("spanId", SPAN_ID, true)
            id("parentSpanId", SPAN_ID, false)
            if ((span["kind"] as? JsonPrimitive)?.longOrNull !in 1L..5L) problems.add("span.kind ${span["kind"]}")
            listOf("startTimeUnixNano", "endTimeUnixNano").forEach {
                if (span[it].text()?.let(DIGITS::matches) != true) problems.add("span.$it ${span[it]}")
            }
            attributes(span["attributes"], problems)
            val code = (span["status"] as? JsonObject)?.get("code")
            if (code != null && (code as? JsonPrimitive)?.longOrNull !in 0L..2L) problems.add("status.code $code")
        }
    }

    private fun attributes(value: JsonElement?, problems: MutableList<String>) {
        if (value == null) return
        val known = setOf("stringValue", "intValue", "boolValue", "doubleValue", "arrayValue", "kvlistValue")
        (value as JsonArray).forEach { element ->
            val attribute = element as JsonObject
            val any = attribute["value"] as? JsonObject
            if (attribute["key"].text().isNullOrEmpty() || any == null || any.keys.size != 1 || any.keys.first() !in known) {
                problems.add("attribute is refused: $attribute")
            }
        }
    }

    private fun nulls(value: JsonElement, at: String, problems: MutableList<String>) {
        when (value) {
            JsonNull -> problems.add("$at is null")
            is JsonObject -> value.forEach { (key, child) -> nulls(child, "$at.$key", problems) }
            is JsonArray -> value.forEachIndexed { index, child -> nulls(child, "$at[$index]", problems) }
            else -> {}
        }
    }
}

/** A queue of answers, after the rules of the server. */
private class CheckedQueue : QueueDispatcher() {
    override fun dispatch(request: RecordedRequest): MockResponse =
        LogTideRules.refusal(request) ?: super.dispatch(request)
}

/** A fake LogTide server: `enqueue` as usual, bodies checked as the real one checks them. */
fun logtideServer(): MockWebServer = MockWebServer().apply { dispatcher = CheckedQueue() }

/** [answers] for a fake LogTide server, asked only for bodies the real one would take. */
fun checked(answers: Dispatcher): Dispatcher = object : Dispatcher() {
    override fun dispatch(request: RecordedRequest): MockResponse =
        LogTideRules.refusal(request) ?: answers.dispatch(request)

    override fun shutdown() = answers.shutdown()
}

/** Fails any test during which a fake server was sent something the real one refuses. */
class LogTideRulesExtension : AfterEachCallback {
    override fun afterEach(context: ExtensionContext) {
        val seen = generateSequence { LogTideRules.violations.poll() }.toList()
        if (seen.isNotEmpty()) {
            throw AssertionError("a LogTide server would have refused: ${seen.take(5).joinToString("\n")}")
        }
    }
}
