package dev.logtide.sdk.transport

import kotlin.test.Test
import kotlin.test.assertEquals

/** The cases that are about time, on a virtual clock: no thread, no waiting. */
class DeliveryClockTest {

    private var now = 0L
    private var refuses: (List<Int>) -> Boolean = { false }
    private val warnings = mutableListOf<String>()
    private var up = true
    private var retryAfter: Long? = null
    private val attempts = mutableListOf<Long>()
    private val received = mutableListOf<Int>()

    private val delivery = Delivery<Int>(
        options = DeliveryOptions(),
        sizeOf = { 100 },
        send = { batch ->
            attempts.add(now)
            if (refuses(batch)) {
                SendOutcome.Refused()
            } else if (up) {
                received.addAll(batch)
                SendOutcome.Accepted()
            } else {
                SendOutcome.Retry(retryAfter)
            }
        },
        clock = { now },
        jitter = { 1.0 },
        background = false,
        onWarning = { warnings.add(it) },
    )

    /** [perSecond] entries a second until [until], stepping the clock by 100 ms. */
    private fun run(until: Long, perSecond: Int, from: Int): Int {
        var next = from
        while (now < until) {
            repeat(perSecond / 10) { delivery.add(next++) }
            delivery.runDue()
            now += 100
        }
        return next
    }

    @Test
    fun `T06 after two batches refused in full the next ones are sent once, until one is accepted`() {
        refuses = { true }
        repeat(1000) { delivery.add(it) }
        delivery.flush(60_000)

        // two batches of 100 split 64 times each, then one request for each of the other eight
        assertEquals(2 * 129 + 8, attempts.size)
        assertEquals(1000, delivery.snapshot().dropped)
        assertEquals(2, warnings.size) // the first refusal, then giving up

        // one is accepted: splitting is allowed again, and a bad entry costs only itself
        refuses = { false }
        repeat(100) { delivery.add(1000 + it) }
        delivery.flush(60_000)
        refuses = { 1150 in it }
        repeat(100) { delivery.add(1100 + it) }
        delivery.flush(60_000)

        assertEquals((1000 until 1200).filter { it != 1150 }, received)
        assertEquals(1001, delivery.snapshot().dropped)
    }

    @Test
    fun `a bad entry among good ones does not count as a batch refused in full`() {
        refuses = { batch -> batch.any { it % 100 == 7 } }
        repeat(500) { delivery.add(it) }
        delivery.flush(60_000)

        assertEquals((0 until 500).filter { it % 100 != 7 }, received)
        assertEquals(5, delivery.snapshot().dropped)
        assertEquals(1, warnings.size)
    }

    @Test
    fun `refused batches of fewer than 10 entries do not stop the splitting`() {
        refuses = { batch -> batch.any { it < 0 } || 50 in batch }
        for (bad in listOf(1, 1, 9, 9)) {
            repeat(bad) { delivery.add(-1) }
            delivery.flush(60_000)
        }
        repeat(100) { delivery.add(it) }
        delivery.flush(60_000)

        assertEquals((0 until 100).filter { it != 50 }, received)
        assertEquals(21, delivery.snapshot().dropped)
        assertEquals(1, warnings.size)
    }

    @Test
    fun `T08 Retry-After is waited out`() {
        up = false
        retryAfter = 40_000
        repeat(100) { delivery.add(it) }
        delivery.runDue()
        now = 39_900
        delivery.runDue()
        assertEquals(1, attempts.size)
        now = 40_000
        delivery.runDue()
        assertEquals(2, attempts.size)
    }

    @Test
    fun `T14 outages of 20 and 60 seconds lose nothing`() {
        for (outage in listOf(20_000L, 60_000L)) {
            for (rate in listOf(50, 100, 200)) {
                received.clear()
                val before = delivery.snapshot().dropped
                up = true
                var sent = run(now + 5_000, rate, 0)
                up = false
                sent = run(now + outage, rate, sent)
                up = true
                sent = run(now + 30_000, rate, sent)
                run(now + 10_000, 0, sent)
                assertEquals((0 until sent).toList(), received.toList(), "outage $outage at $rate/s")
                assertEquals(before, delivery.snapshot().dropped)
            }
        }
    }

    @Test
    fun `the pause doubles to 10 seconds and a batch is given up after 30 retries`() {
        up = false
        repeat(100) { delivery.add(it) }
        while (now < 600_000 && delivery.snapshot().dropped == 0L) {
            delivery.runDue()
            now += 100
        }
        assertEquals(31, attempts.size)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L), attempts.zipWithNext { a, b -> b - a }.take(4))
        assertEquals(100, delivery.snapshot().dropped)
    }
}
