package dev.logtide.sdk

import dev.logtide.sdk.models.LogEntry
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId

/**
 * A server refuses a whole batch for one field of one entry that it does not
 * accept. What an application or a hook can put in an entry is made acceptable
 * here, and what had to be taken out of a field is kept in the metadata.
 */
internal object ServerShape {

    private const val MAX_SERVICE = 100
    private val SPAN_ID = Regex("[a-fA-F0-9]{16}")
    private val TRACE_ID = Regex("[a-fA-F0-9]{32}")
    private val GUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val UTC = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?Z""")

    fun of(entry: LogEntry): LogEntry {
        val moved = mutableMapOf<String, Any>()

        val spanId = entry.spanId?.takeIf(SPAN_ID::matches)?.lowercase()
        if (spanId == null) entry.spanId?.let { moved["span_id"] = it }
        val sessionId = entry.sessionId?.takeIf(GUID::matches)
        if (sessionId == null) entry.sessionId?.let { moved["session_id"] = it }
        val time = time(entry.time)
        if (time == null) moved["time"] = entry.time

        return entry.copy(
            service = entry.service.ifEmpty { "unknown" }.let(::cut),
            message = entry.message.ifEmpty { "(empty message)" },
            time = time ?: Instant.now().toString(),
            // any text is accepted; one in the W3C form is written in lower case
            traceId = entry.traceId?.takeIf { it.isNotBlank() }
                ?.let { if (TRACE_ID.matches(it)) it.lowercase() else it },
            spanId = spanId,
            sessionId = sessionId,
            // what the caller has under the same name wins
            metadata = if (moved.isEmpty()) entry.metadata else moved + entry.metadata.orEmpty(),
        )
    }

    private fun cut(service: String): String {
        if (service.length <= MAX_SERVICE) return service
        val end = if (service[MAX_SERVICE - 1].isHighSurrogate()) MAX_SERVICE - 1 else MAX_SERVICE
        return service.substring(0, end)
    }

    /** In UTC with a `Z`, or null when it is not a time. A time without a zone is local time. */
    private fun time(value: String): String? {
        fun parsed(read: () -> Instant) = runCatching(read).getOrNull()?.toString()?.takeIf(UTC::matches)
        val utc = parsed { OffsetDateTime.parse(value).toInstant() }
        if (utc != null) return if (UTC.matches(value)) value else utc
        return parsed { LocalDateTime.parse(value).atZone(ZoneId.systemDefault()).toInstant() }
    }
}
