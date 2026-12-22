package dev.logtide.sdk.transport

import kotlin.test.Test
import kotlin.test.assertEquals

/** The cases that are about time, on a virtual clock: no thread, no waiting. */
class DeliveryClockTest {

    private var now = 0L
    private var up = true
    private var retryAfter: Long? = null
    private val attempts = mutableListOf<Long>()
    private val received = mutableListOf<Int>()

    private val delivery = Delivery<Int>(
        options = DeliveryOptions(),
        sizeOf = { 100 },
        send = { batch ->
            attempts.add(now)
            if (up) {
                received.addAll(batch)
                SendOutcome.Accepted()
            } else {
                SendOutcome.Retry(retryAfter)
            }
        },
        clock = { now },
        jitter = { 1.0 },
        background = false,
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
