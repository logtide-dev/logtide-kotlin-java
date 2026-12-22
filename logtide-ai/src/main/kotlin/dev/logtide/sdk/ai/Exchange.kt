package dev.logtide.sdk.ai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionException

/** What differs between the providers. */
internal class Provider(
    val name: String,
    val endpoint: (path: List<String>) -> Endpoint?,
    /** Prefix of the exception classes of the client. */
    val errorPrefix: String,
) {
    /** The class the client throws for this HTTP status. */
    fun statusError(status: Int): String = when (status) {
        400 -> "BadRequestException"
        401 -> "UnauthorizedException"
        403 -> "PermissionDeniedException"
        404 -> "NotFoundException"
        422 -> "UnprocessableEntityException"
        429 -> "RateLimitException"
        in 500..599 -> "InternalServerException"
        else -> "UnexpectedStatusCodeException"
    }
}

/** Where the requests of a client take their conversation and parent from. */
internal sealed class Source {
    /** The thread that sends: a synchronous client. */
    object AtSend : Source()

    /** What was there when the application made the call, even nothing. */
    class Fixed(val captured: Captured, val abort: Abort? = null) : Source()

    /** An object made to send many times: each send, else where it was made while that goes on. */
    class AtEachSend(val creation: Captured) : Source()

    fun captured(): Captured = when (this) {
        AtSend -> atSend()
        is Fixed -> captured
        is AtEachSend -> atSend().takeUnless { it.isEmpty } ?: creation.stillOpen()
    }

    private fun atSend() = submitted.get() ?: Captured.now()
}

/** What was there when a task was handed to the executor that now sends the request. */
internal val submitted = ThreadLocal<Captured?>()

/** The application gave up on a call, maybe before the request existed. */
internal class Abort {
    private var aborted = false
    private var closing = false
    private var exchange: Exchange? = null

    @Synchronized
    fun attach(next: Exchange) {
        exchange = next
        if (closing) next.closing()
        if (aborted) next.cancelled()
    }

    /** The caller is closing what the call returned: reads may now fail. */
    @Synchronized
    fun closing() {
        closing = true
        exchange?.closing()
    }

    @Synchronized
    fun abort() {
        aborted = true
        exchange?.cancelled()
    }
}

/** Records the requests of one wrapped client, at its transport. */
internal class Recorder(
    private val provider: Provider,
    private val options: AiOptions,
    private val source: Source,
) {

    /** Starts the span of a request, or returns null when it is not a model call. */
    fun begin(
        post: Boolean,
        path: List<String>,
        retries: () -> Int,
        body: () -> ByteArray?,
    ): Exchange? = attempt {
        if (!post || !sdkReady()) return@attempt null
        val endpoint = provider.endpoint(path) ?: return@attempt null
        val request = attempt { body()?.let { parseJson(it.decodeToString()).obj } }
        val context = source.captured()
        val conversationId = context.conversationId ?: options.conversationId
            ?: request.text("conversation") ?: request.obj("conversation").text("id")
        val content = if (options.captureContent) attempt { request?.let(endpoint.request) } else null
        val call = beginCall(
            AiCallInfo(
                operation = endpoint.operation,
                provider = options.provider ?: provider.name,
                model = request.text("model"),
                captureContent = options.captureContent,
                systemInstructions = content?.first,
                inputMessages = content?.second,
            ),
            context.withConversationId(conversationId),
        ) ?: return@attempt null
        safe { retries().takeIf { it > 0 }?.let { call.set("http.request.resend_count", it.toLong()) } }
        val exchange = Exchange(provider, endpoint, call, streaming = request?.get("stream")?.toString() == "true")
        call.finisher = exchange::finish
        (source as? Source.Fixed)?.abort?.attach(exchange)
        exchange
    }
}

private const val MAX_BODY = 4 * 1024 * 1024
private const val TAIL = 8 * 1024
private const val MAX_LINE = 8 * 1024 * 1024
private val CODE = Regex("^[a-z0-9_]{1,64}$")

/** Follows one request until its answer is known. */
internal class Exchange(
    private val provider: Provider,
    private val endpoint: Endpoint,
    private val call: Call,
    private var streaming: Boolean,
) {
    private var done = false
    private var status = 0
    private var broken = false
    private var lastByte: Instant? = null

    @Volatile
    private var closing = false

    /** The caller is closing the response: a read in progress may now fail. */
    fun closing() {
        closing = true
    }

    // what was read of the response
    private var collector: Collector? = null
    private var events: EventReader? = null
    private var body: ByteArrayOutputStream? = null
    private var tail = ByteArray(0)

    @Synchronized
    fun response(status: Int, contentType: String?) {
        if (done) return
        this.status = status
        if (status >= 400) {
            call.set("http.response.status_code", status.toLong())
            // the message is only in the body, and only wanted with content on
            if (!call.captureContent) finish()
            return
        }
        val media = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (media == "text/event-stream" || (streaming && "json" !in media)) {
            streaming = true
            collector = endpoint.stream(call.captureContent)
            events = EventReader(::event)
        }
    }

    /** The request did not get an answer, or reading it failed. */
    @Synchronized
    fun failed(error: Throwable) {
        if (done) return
        if (closing && streaming) return finish()
        var cause = error
        while (cause is CompletionException) cause = cause.cause ?: break
        if (cause is CancellationException) return cancelled()
        if (status >= 400) return finish()
        broken = true
        safe {
            val type = if (cause is IOException) "${provider.errorPrefix}IoException" else cause.javaClass.simpleName
            call.fail(type, cause.message, cause)
        }
        finish()
    }

    /** The caller gave up: an abandoned stream is not an error, an aborted plain call is one. */
    @Synchronized
    fun cancelled() {
        if (done) return
        if (!streaming) safe { call.fail("CancellationException") }
        finish()
    }

    private fun event(data: String) {
        if (done) return
        if (data.startsWith("[DONE]")) return finish()
        val event = parseJson(data).obj ?: return
        val type = event.text("type")
        val failure = event.obj("error") ?: event.takeIf { type == "error" }
        if (failure != null) {
            reported(failure)
            return finish()
        }
        safe { collector?.add(event) }
        // the caller may well stop here without closing the stream
        if (type == "message_stop" || type == "response.completed" ||
            type == "response.incomplete" || type == "response.failed"
        ) {
            finish()
        }
    }

    /** A failure the provider put inside a successful response. */
    private fun reported(failure: JsonObject?) {
        // a short code is safe to record; anything longer could be free text
        val type = listOf("code", "type").mapNotNull { failure.text(it) }
            .firstOrNull { it != "error" && CODE.matches(it) } ?: "response_failed"
        call.fail(type, failure.text("message"))
    }

    @Synchronized
    fun data(bytes: ByteArray, offset: Int, length: Int) {
        if (done || length <= 0) return
        lastByte = Instant.now()
        safe {
            val reader = events
            if (reader != null) {
                reader.feed(bytes, offset, length)
                return@safe
            }
            val kept = body ?: ByteArrayOutputStream().also { body = it }
            val room = minOf(MAX_BODY - kept.size(), length).coerceAtLeast(0)
            kept.write(bytes, offset, room)
            if (room < length) {
                tail += bytes.copyOfRange(offset + room, offset + length)
                if (tail.size > TAIL) tail = tail.copyOfRange(tail.size - TAIL, tail.size)
            }
        }
    }

    /** Record what was collected and end the span; only the first time counts. */
    @Synchronized
    fun finish() {
        if (done) return
        done = true
        safe { collect() }
        body = null
        collector = null
        events = null
        // a stream ends with its last byte, however long it then stayed open
        call.end(if (streaming && !broken) lastByte else null)
    }

    private fun collect() {
        val text = body?.toByteArray()?.decodeToString()
        if (status >= 400) {
            val message = text?.let { parseJson(it).obj.obj("error").text("message") }
            call.fail(provider.statusError(status), message)
            return
        }
        val data = collector?.result()
            ?: text?.let { if (tail.isEmpty()) parseJson(it).obj else outline(it, tail.decodeToString()) }
            ?: return
        endpoint.response(call, data)
        val failure = data.obj("error")
        if (failure != null || data.text("status") == "failed") reported(failure)
    }

    /** What a response too long to keep says at its start and its end, such as a large batch of embeddings. */
    private fun outline(head: String, tail: String): JsonObject {
        val start = head.take(TAIL)
        val end = head.takeLast(TAIL) + tail
        fun field(name: String, text: String) = Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)
        val usage = end.lastIndexOf("\"usage\"").takeIf { it >= 0 }?.let { at ->
            val open = end.indexOf('{', at)
            var depth = 0
            var close = -1
            var i = open
            while (open >= 0 && i < end.length && close < 0) {
                if (end[i] == '{') depth++ else if (end[i] == '}' && --depth == 0) close = i
                i++
            }
            if (close < 0) null else parseJson(end.substring(open, close + 1))
        }
        // a chat completion gives it before the content, not after
        val finishReason = field("finish_reason", end) ?: field("finish_reason", start)
        return jsonObject(
            "id" to string(field("id", start)),
            "model" to string(field("model", start) ?: field("model", end)),
            "status" to string(field("status", start)),
            "stop_reason" to string(field("stop_reason", end)),
            "choices" to finishReason?.let { JsonArray(listOf(jsonObject("finish_reason" to string(it)))) },
            "usage" to usage,
        )
    }

    /** The body as the client reads it: handed on unchanged, nothing read ahead. */
    fun watch(stream: InputStream): InputStream = object : FilterInputStream(stream) {
        @Volatile
        private var closed = false

        override fun read(): Int = watched {
            super.read().also { if (it >= 0) data(byteArrayOf(it.toByte()), 0, 1) }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int = watched {
            `in`.read(b, off, len).also { if (it > 0) data(b, off, it) }
        }

        private inline fun watched(read: () -> Int): Int {
            val count = try {
                read()
            } catch (e: Throwable) {
                // closing the transport may abort a read in progress
                if (closed) finish() else failed(e)
                throw e
            }
            if (count < 0) finish()
            return count
        }

        override fun markSupported(): Boolean = false

        override fun close() {
            closed = true
            closing()
            try {
                super.close()
            } finally {
                finish()
            }
        }
    }
}

/** Splits a server-sent event stream as it goes by. */
internal class EventReader(private val handle: (String) -> Unit) {
    private val line = ByteArrayOutputStream()
    private val data = StringBuilder()

    fun feed(bytes: ByteArray, offset: Int, length: Int) {
        var start = offset
        val end = offset + length
        for (i in offset until end) {
            if (bytes[i] != '\n'.code.toByte()) continue
            append(bytes, start, i)
            start = i + 1
            val text = line.toByteArray().decodeToString().removeSuffix("\r")
            line.reset()
            if (text.isEmpty()) {
                if (data.isNotEmpty()) handle(data.toString().removeSuffix("\n"))
                data.setLength(0)
            } else if (text.startsWith("data:") && data.length + text.length <= MAX_LINE) {
                data.append(text.removePrefix("data:").removePrefix(" ")).append('\n')
            }
        }
        append(bytes, start, end)
    }

    private fun append(bytes: ByteArray, from: Int, to: Int) {
        if (to > from && line.size() + (to - from) <= MAX_LINE) line.write(bytes, from, to - from)
    }
}
