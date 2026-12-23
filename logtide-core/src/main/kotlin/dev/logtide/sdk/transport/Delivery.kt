package dev.logtide.sdk.transport

import dev.logtide.sdk.enums.CircuitState
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** What became of one request. */
sealed class SendOutcome {
    /** A 2xx; [rejected] entries of it were not taken. */
    data class Accepted(val rejected: Int = 0) : SendOutcome()

    /** No answer, a timeout, 408, 429 or 5xx: the same batch goes again. */
    data class Retry(val retryAfterMs: Long? = null) : SendOutcome()

    /** 400 or 413: the batch is cut in halves to leave out what the server will not take. */
    data class Refused(val status: Int = 400, val reason: String? = null) : SendOutcome()

    /** 401, 403 or another 4xx: dropped. */
    data class Rejected(val status: Int, val reason: String? = null) : SendOutcome()
}

data class DeliveryOptions(
    val batchSize: Int = 100,
    val flushIntervalMs: Long = 5_000,
    val maxBufferSize: Int = 20_000,
    val maxBufferBytes: Long = 16L * 1024 * 1024,
    val maxBatchBytes: Int = 5 * 1024 * 1024,
    val maxRetries: Int = 30,
    val retryDelayMs: Long = 1_000,
    /** Failed requests in a row that open the breaker; 0 disables it. */
    val circuitBreakerThreshold: Int = 5,
    val circuitBreakerResetMs: Long = 10_000,
)

data class DeliveryStats(
    val sent: Long,
    val dropped: Long,
    val errors: Long,
    val retries: Long,
    val circuitBreakerTrips: Long,
    val avgLatencyMs: Double,
    val state: CircuitState,
)

private const val MAX_PER_REQUEST = 1000
private const val MAX_PAUSE_MS = 10_000L
private const val MAX_RETRY_AFTER_MS = 300_000L
private const val MAX_SPLITS = 64
/** Smallest batch whose refusal says something about the server rather than about its entries. */
private const val MIN_FOR_REFUSAL = 10
private const val LATENCIES = 100

/**
 * The buffer of one signal and the sending of it: one request at a time, oldest
 * first, kept while the server cannot take it. Used by the log client and by the
 * span processor of `logtide-otel`; applications have no need of it.
 *
 * With [background] a daemon thread sends, so that neither the thread that
 * captures nor a cancelled coroutine can stall or lose a batch. Without it the
 * owner calls [runDue], which lets a test drive the clock.
 */
class Delivery<T>(
    private val options: DeliveryOptions,
    private val send: (List<T>) -> SendOutcome,
    /** Bytes one entry adds to a request body. */
    private val sizeOf: (T) -> Int,
    /** Bytes of a request body around its entries. */
    private val envelopeBytes: Int = 64,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val jitter: () -> Double = { ThreadLocalRandom.current().nextDouble(0.8, 1.0) },
    private val background: Boolean = true,
    name: String = "logtide-delivery",
    private val onWarning: (String) -> Unit = {},
) {
    private class Entry<T>(val seq: Long, val value: T, val bytes: Int)

    /** What the pieces of one batch share. */
    private class Origin(val size: Int) {
        var remaining = size
        var splits = 0
        var accepted = false
        /** Some of it was lost for another reason than a refusal. */
        var otherwise = false
    }

    private class Batch<T>(val entries: ArrayDeque<Entry<T>>, val origin: Origin = Origin(entries.size)) {
        var attempts = 0
        var abandoned = false
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    private val queue = ArrayDeque<Entry<T>>()
    /** Batches waiting to go again: older than anything in [queue]. */
    private val front = ArrayDeque<Batch<T>>()
    private var inFlight: Batch<T>? = null

    // of what waits, in the front and in the queue
    private var count = 0
    private var bytes = 0L

    private var lastSeq = 0L
    private var drainUntil = 0L
    private var force = false
    private var closed = false
    private var lastTick = clock()

    private var failures = 0
    private var pauseUntil = 0L
    private var openUntil = 0L
    private var state = CircuitState.CLOSED
    private var attempts = 0L
    private var warned = false
    private var warnedRefused = false
    /** Batches in a row of which the server took nothing. */
    private var refusedInFull = 0
    private var warnedRefusal = false

    private var sent = 0L
    private var dropped = 0L
    private var errors = 0L
    private var retries = 0L
    private var trips = 0L
    private val latencies = ArrayDeque<Double>()

    private val limit = options.batchSize.coerceIn(1, MAX_PER_REQUEST)

    init {
        if (background) thread(isDaemon = true, name = name) { work() }
    }

    /** Keep [value] to be sent. Never blocks on the network and never throws. */
    fun add(value: T) {
        val size = sizeOf(value)
        lock.withLock {
            if (closed) {
                dropped++
                return
            }
            queue.addLast(Entry(++lastSeq, value, size))
            count++
            bytes += size
            trim()
            if (queue.size >= limit) changed.signalAll()
        }
    }

    /** Count an entry that could not even be kept. */
    fun drop() = lock.withLock { dropped++ }

    /**
     * Send what is buffered now, trying at least once even while the breaker is
     * open or a pause is running. True when all of it has gone or been refused.
     */
    fun flush(timeoutMs: Long): Boolean = lock.withLock {
        val mark = lastSeq
        if (!pending(mark)) return true
        drainUntil = maxOf(drainUntil, mark)
        force = true
        val before = attempts
        val deadline = clock() + timeoutMs
        changed.signalAll()
        try {
            while (pending(mark)) {
                val now = clock()
                if (attempts > before && inFlight == null) {
                    if (state == CircuitState.OPEN) return false
                    if (maxOf(pauseUntil, openUntil) >= deadline) return false
                }
                if (now >= deadline) return false
                if (background) {
                    changed.await(minOf(deadline - now, 20), TimeUnit.MILLISECONDS)
                } else {
                    lock.unlock()
                    try {
                        if (!pump()) return false
                    } finally {
                        lock.lock()
                    }
                }
            }
            true
        } finally {
            force = false
        }
    }

    /** [flush], then stop. What is left is dropped and counted. */
    fun close(timeoutMs: Long) {
        if (lock.withLock { closed }) return
        flush(timeoutMs)
        lock.withLock {
            if (closed) return
            closed = true
            dropped += count
            inFlight?.let {
                it.abandoned = true
                dropped += it.entries.size
            }
            queue.clear()
            front.clear()
            count = 0
            bytes = 0
            changed.signalAll()
        }
    }

    fun snapshot(): DeliveryStats = lock.withLock {
        DeliveryStats(sent, dropped, errors, retries, trips, if (latencies.isEmpty()) 0.0 else latencies.average(), state)
    }

    fun resetStats() = lock.withLock {
        sent = 0
        dropped = 0
        errors = 0
        retries = 0
        trips = 0
        latencies.clear()
    }

    /** Send everything that is due. */
    fun runDue() {
        while (pump()) {
            // until nothing is due
        }
    }

    private fun work() {
        while (true) {
            try {
                if (pump()) continue
                lock.withLock {
                    if (closed) return
                    if (!due(clock())) changed.await(wait(clock()), TimeUnit.MILLISECONDS)
                }
            } catch (_: InterruptedException) {
                return
            } catch (e: Exception) {
                onWarning("delivery failed: ${e.javaClass.name}")
            }
        }
    }

    private fun wait(now: Long): Long {
        val tick = options.flushIntervalMs - (now - lastTick)
        val blocked = maxOf(pauseUntil, openUntil) - now
        val next = if (count > 0 && blocked > 0) minOf(blocked, maxOf(tick, 1)) else tick
        return next.coerceAtLeast(1)
    }

    private fun due(now: Long): Boolean {
        if (now - lastTick >= options.flushIntervalMs) {
            drainUntil = lastSeq
            lastTick = now
        }
        if (closed || inFlight != null || count == 0) return false
        if (force) return true
        if (now < maxOf(pauseUntil, openUntil)) return false
        return front.isNotEmpty() || queue.size >= limit || queue.first().seq <= drainUntil
    }

    private fun pending(mark: Long): Boolean =
        (inFlight?.entries?.firstOrNull()?.seq ?: Long.MAX_VALUE) <= mark ||
            (front.firstOrNull()?.entries?.firstOrNull()?.seq ?: Long.MAX_VALUE) <= mark ||
            (queue.firstOrNull()?.seq ?: Long.MAX_VALUE) <= mark

    /** Make one request if one is due. */
    private fun pump(): Boolean {
        val batch: Batch<T>
        val whileOpen: Boolean
        lock.withLock {
            val now = clock()
            if (!due(now)) return false
            force = false
            whileOpen = state == CircuitState.OPEN && now < openUntil
            if (state == CircuitState.OPEN && !whileOpen) state = CircuitState.HALF_OPEN
            batch = next()
            inFlight = batch
        }
        val started = System.nanoTime()
        val outcome = try {
            send(batch.entries.map { it.value })
        } catch (e: Exception) {
            SendOutcome.Retry()
        } catch (e: StackOverflowError) {
            SendOutcome.Retry()
        }
        lock.withLock {
            inFlight = null
            attempts++
            if (!batch.abandoned) handle(outcome, batch, whileOpen, (System.nanoTime() - started) / 1_000_000.0)
            changed.signalAll()
        }
        return true
    }

    private fun next(): Batch<T> {
        val batch = front.removeFirstOrNull() ?: ArrayDeque<Entry<T>>().let { entries ->
            var size = envelopeBytes.toLong()
            while (entries.size < limit && queue.isNotEmpty()) {
                size += queue.first().bytes + 1
                if (entries.isNotEmpty() && size > options.maxBatchBytes) break
                entries.addLast(queue.removeFirst())
            }
            Batch(entries)
        }
        count -= batch.entries.size
        bytes -= batch.entries.sumOf { it.bytes.toLong() }
        return batch
    }

    private fun putBack(batch: Batch<T>) {
        front.addFirst(batch)
        count += batch.entries.size
        bytes += batch.entries.sumOf { it.bytes.toLong() }
    }

    private fun handle(outcome: SendOutcome, batch: Batch<T>, whileOpen: Boolean, latency: Double) {
        val size = batch.entries.size
        when (outcome) {
            is SendOutcome.Accepted -> {
                answered()
                batch.origin.accepted = true
                refusedInFull = 0
                warnedRefusal = false
                sent += size - outcome.rejected
                dropped += outcome.rejected
                latencies.addLast(latency)
                if (latencies.size > LATENCIES) latencies.removeFirst()
            }
            is SendOutcome.Retry -> {
                errors++
                failures++
                val now = clock()
                val backoff = minOf(options.retryDelayMs shl minOf(failures - 1, 20), MAX_PAUSE_MS)
                pauseUntil = now + (outcome.retryAfterMs?.coerceIn(0, MAX_RETRY_AFTER_MS)
                    ?: (backoff * jitter()).toLong())
                val threshold = options.circuitBreakerThreshold
                if (!whileOpen && threshold > 0 && (state == CircuitState.HALF_OPEN || failures >= threshold)) {
                    trips++
                    state = CircuitState.OPEN
                    openUntil = now + options.circuitBreakerResetMs
                }
                // an attempt forced while the breaker is open does not use up a retry
                if (!whileOpen) batch.attempts++
                if (batch.attempts > options.maxRetries) {
                    batch.origin.otherwise = true
                    dropped += size
                } else {
                    retries++
                    putBack(batch)
                    trim()
                }
                // after an outage everything that waited goes, not only full batches
                drainUntil = lastSeq
            }
            is SendOutcome.Refused -> {
                // said once: entries the server will not take are lost, and nobody else would know
                if (!warnedRefused) {
                    warnedRefused = true
                    onWarning("the server refused a batch (HTTP ${outcome.status}): ${outcome.reason ?: "no reason given"}")
                }
                errors++
                answered()
                // after two batches refused in full, the next ones are tried once
                val giveUp = refusedInFull >= 2
                if (!giveUp && size > 1 && batch.origin.splits < MAX_SPLITS) {
                    batch.origin.splits++
                    val half = (size + 1) / 2
                    putBack(Batch(ArrayDeque(batch.entries.subList(half, size)), batch.origin))
                    putBack(Batch(ArrayDeque(batch.entries.subList(0, half)), batch.origin))
                    drainUntil = lastSeq
                } else {
                    dropped += size
                    refused(batch.origin, size)
                    if (giveUp && !warnedRefusal) {
                        warnedRefusal = true
                        onWarning("the server refuses everything: batches are dropped until it accepts one")
                    }
                }
            }
            is SendOutcome.Rejected -> {
                batch.origin.otherwise = true
                errors++
                dropped += size
                if (!warned) {
                    warned = true
                    onWarning(
                        "the server did not accept a batch (HTTP ${outcome.status}), entries are dropped: " +
                            (outcome.reason ?: "no reason given")
                    )
                }
            }
        }
    }

    /** [size] entries of [origin] are gone for good because the server would not take them. */
    private fun refused(origin: Origin, size: Int) {
        origin.remaining -= size
        val inFull = origin.remaining <= 0 && !origin.accepted && !origin.otherwise
        if (inFull && origin.size >= MIN_FOR_REFUSAL) refusedInFull++
    }

    /** The server answered: it is not down. */
    private fun answered() {
        failures = 0
        pauseUntil = 0
        openUntil = 0
        state = CircuitState.CLOSED
    }

    /** Drop the oldest until the buffer is within both limits. */
    private fun trim() {
        while (count > options.maxBufferSize || bytes > options.maxBufferBytes) {
            val batch = front.firstOrNull()
            val oldest = if (batch != null) {
                batch.origin.otherwise = true
                batch.entries.removeFirst().also { if (batch.entries.isEmpty()) front.removeFirst() }
            } else {
                queue.removeFirst()
            }
            count--
            bytes -= oldest.bytes
            dropped++
        }
    }
}
