package com.vpn4tv.app.bg

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Watches one piece of work from a thread of its own: when it has not ended within [limitMs], [onHang] is called,
 * once. A work that ends at the last moment is either ended or hung, never both.
 *
 * For a reload and a stop of the VPN. A reload that never ends inside the core leaves a tunnel nothing reads from:
 * every app on the device is without a network, and a stop then said "Disconnected" and left the tunnel there. A
 * customer's TV was cured by pulling its plug (2026-12-28). Only the end of the process takes such a tunnel away.
 */
internal class HangWatch(limitMs: Long, name: String, onHang: () -> Unit) {
    private val ended = CountDownLatch(1)
    private val settled = AtomicBoolean(false)

    init {
        Thread {
            val inTime = try { ended.await(limitMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { true }
            if (!inTime && settled.compareAndSet(false, true)) onHang()
        }.apply { this.name = "hang-watch-$name"; isDaemon = true }.start()
    }

    /** The work is over. False when it had been given up already. */
    fun end(): Boolean {
        val first = settled.compareAndSet(false, true)
        ended.countDown()
        return first
    }
}
