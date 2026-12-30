package com.vpn4tv.app.utils

import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import com.vpn4tv.app.bg.BoxService
import com.vpn4tv.app.constant.Status
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * How much the app has carried since the VPN started, minute by minute: nearly all of it is the tunnel's, for the
 * sockets to the servers are the app's own. For the support report: a browser that goes past the VPN and a server that
 * gives nothing look the same on a customer's photo (SaluteTV, 2026-12-29); here the one is a row of zeros and the
 * other is not. One number for both directions: Android counts what comes from a server, and what the core then passes
 * on to the other apps counts as sent, so «received» and «sent» come out the same (emulator, 2026-12-30).
 */
object OwnTraffic {
    internal class Mark(val at: Long, val bytes: Long)

    private const val MINUTE_MS = 60_000L
    private const val MINUTES = 15

    private val marks = ArrayDeque<Mark>()
    private var first: Mark? = null
    private var counting: Job? = null

    /** The VPN has started. Any thread; the counting ends with the VPN by itself. */
    @OptIn(DelicateCoroutinesApi::class)
    @Synchronized
    fun begin() {
        counting?.cancel()
        marks.clear()
        first = now()?.also(marks::add) ?: return
        counting = GlobalScope.launch(Dispatchers.Default) {
            while (true) {
                delay(MINUTE_MS)
                if (BoxService.globalStatus.value != Status.Started) break
                mark()
            }
        }
    }

    @Synchronized
    private fun mark() {
        marks.add(now() ?: return)
        while (marks.size > MINUTES + 1) marks.removeFirst()
    }

    /** For the report; null before the first start. */
    @Synchronized
    fun line(): String? {
        val first = first ?: return null
        return line(first, marks.toList() + listOfNotNull(now()))
    }

    private fun now(): Mark? {
        val bytes = TrafficStats.getUidRxBytes(Process.myUid())
        // Some devices do not count (UNSUPPORTED, -1).
        return if (bytes < 0) null else Mark(SystemClock.elapsedRealtime(), bytes)
    }

    internal fun line(first: Mark, marks: List<Mark>): String {
        val last = marks.last()
        val minutes = marks.zipWithNext { a, b -> b.bytes - a.bytes }.asReversed()
        return "traffic: ${mb(last.bytes - first.bytes)} MB since the start ${(last.at - first.at) / 60_000} min ago; " +
            "per minute, the newest first: ${minutes.joinToString(" ") { mb(it) }}"
    }

    private fun mb(bytes: Long): String = String.format(Locale.US, if (bytes < 100_000) "%.2f" else "%.1f", bytes / 1_000_000.0)
}
