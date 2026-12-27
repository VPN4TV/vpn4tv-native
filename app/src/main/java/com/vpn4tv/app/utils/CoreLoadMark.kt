package com.vpn4tv.app.utils

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.vpn4tv.app.bg.BoxService
import com.vpn4tv.app.constant.Status
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Deaths nobody tells of: the process ends while the core is being loaded. The Go runtime inside libbox.so may give up before
 * any of our reporters is armed. From 5.3.0 to 5.8.7 it did so on a part of 32-bit TVs, half a second after the start (a kernel
 * version it could not parse): exit code 2, no tombstone, no Java exception, a black screen for the user, and two months
 * without one report.
 *
 * A small file says «the core is being loaded»: written right before the first touch of libbox ([begin]), removed once the
 * core is set up or has failed with an exception, and before an end that has a report of its own: a Java crash, the app's own
 * restart ([done]). Found at a start, it means that the process before this one ended in between. Once can be anything: loading
 * takes 10 to 20 s on slow flash, and the user, the low-memory killer or a power cut ends it too. [REPORT_AFTER] times in a
 * row, within [TOGETHER_MS] of one another and not explained by Android's own record (Android 11+), are reported, once until the
 * core loads again and at most once a day for a version: the kernel, the firmware, the memory and those records, nothing of
 * the user's.
 *
 * The report leaves before the core is touched again, for a background upload would die with the process: the thread that
 * loads the core waits for it ([WAIT_MS]), and only then. The screen is drawn meanwhile. The mark never keeps the core from
 * being loaded: a slow TV that was switched off twice would lose its VPN.
 */
object CoreLoadMark {
    private const val TAG = "CoreLoadMark"
    private const val FILE = "core_load"
    internal const val REPORT_AFTER = 2

    /** Ends further apart are not «in a row»: a TV whose low-memory killer ends the start at boot, day after day. */
    internal const val TOGETHER_MS = 60L * 60 * 1000
    internal const val EVERY_MS = 24L * 60 * 60 * 1000

    /** A cheap TV takes seconds for its first TLS connection. */
    private const val WAIT_MS = 15_000L

    /** While the VPN is starting: BoxService's watchdog ends a start that takes 45 s, the core's load included. */
    private const val WAIT_VPN_MS = 4_000L
    private const val PREFS = "diagnostics"
    private const val KEY_DEATHS_TOLD = "core_load_deaths_told_at"
    private const val KEY_DEATHS_TOLD_VC = "core_load_deaths_told_vc"
    private const val KEY_GIVE_UPS_TOLD = "core_gave_up_told_at"

    /** What Go's runtime ends the process with when it gives up this early; the app never exits with it itself. */
    internal const val GO_GAVE_UP = 2

    /** [starts] in a row in which the core began to load, the last of them included; [told]: the report has gone. */
    internal data class Mark(val versionCode: Int, val starts: Int, val firstAt: Long, val lastAt: Long, val told: Boolean) {
        fun text(): String = "$versionCode $starts $firstAt $lastAt ${if (told) 1 else 0}"
    }

    private val lock = Any()

    private fun file(context: Context) = File(context.noBackupFilesDir, FILE)

    private fun read(context: Context): Mark? = runCatching {
        file(context).takeIf { it.exists() }?.readText()?.let(::parse)
    }.getOrNull()

    /** Null for anything but a whole mark: a process may end while it writes it. */
    internal fun parse(text: String): Mark? {
        val parts = text.trim().split(' ')
        if (parts.size != 5) return null
        return Mark(
            parts[0].toIntOrNull() ?: return null,
            parts[1].toIntOrNull()?.takeIf { it > 0 } ?: return null,
            parts[2].toLongOrNull() ?: return null,
            parts[3].toLongOrNull() ?: return null,
            when (parts[4]) { "0" -> false; "1" -> true; else -> return null },
        )
    }

    /** The mark of the start that begins now, after [previous]. Another version, or a start long after, counts anew. */
    internal fun next(previous: Mark?, versionCode: Int, now: Long): Mark = when {
        previous == null || previous.versionCode != versionCode -> Mark(versionCode, 1, now, now, told = false)
        now - previous.lastAt !in 0..TOGETHER_MS -> previous.copy(starts = 1, firstAt = now, lastAt = now)
        else -> previous.copy(starts = previous.starts + 1, lastAt = now)
    }

    /**
     * [toldAt], [toldVersion]: the last such report of this device, 0 for none. A new version is heard at once: that it dies as
     * well must not look like a cure. A clock set back counts as long ago.
     */
    internal fun due(mark: Mark?, versionCode: Int, toldAt: Long, toldVersion: Int, now: Long): Boolean =
        mark != null && mark.versionCode == versionCode && mark.starts >= REPORT_AFTER && !mark.told &&
            (toldAt <= 0L || toldVersion != versionCode || now - toldAt !in 0 until EVERY_MS)

    /**
     * Android's record of the last start's end says who ended it, and it was not the core: the user, an update, the low-memory
     * killer, a kill (a firmware's guard, the app's own restart), or a crash or a hang with a report of its own.
     */
    internal fun explained(end: ExitReasons.Exit?): Boolean = end != null && (
        end.selfRestart || when (end.reason) {
            // Go gave up, a signal of its own (not a kill), a crash in native code, or no reason at all.
            ApplicationExitInfo.REASON_EXIT_SELF, ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_UNKNOWN, ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> false
            ApplicationExitInfo.REASON_SIGNALED -> end.status == 9
            else -> true
        }
    )

    /**
     * Right before the first touch of libbox in the process, on the thread that loads it (it may wait here, see above).
     * Never throws.
     */
    fun begin(context: Context, versionCode: Int) {
        reportPrevious(context, versionCode)
        synchronized(lock) {
            runCatching { file(context).writeText(next(read(context), versionCode, System.currentTimeMillis()).text()) }
        }
    }

    private fun reportPrevious(context: Context, versionCode: Int) {
        try {
            val mark = synchronized(lock) { read(context) } ?: return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val told = prefs.getLong(KEY_DEATHS_TOLD, 0L)
            if (!due(mark, versionCode, told, prefs.getInt(KEY_DEATHS_TOLD_VC, 0), System.currentTimeMillis())) return
            // All of it on its own thread: the wait below has an end, the system's answer on the exits may not.
            val sending = Thread({
                try {
                    val exits = ExitReasons.recent(context, 5)
                    if (explained(ExitReasons.firstSince(exits, mark.lastAt))) {
                        synchronized(lock) { read(context)?.takeIf { it == mark }?.let { file(context).delete() } }
                        return@Thread
                    }
                    val text = report(mark, device(context), exits.map(ExitReasons::line))
                    Log.e(TAG, text)
                    if (CrashUpload.post(text, "", "exit")) {
                        // The core may be loading by now, or loaded: the mark is changed as it is, or left gone.
                        synchronized(lock) { read(context)?.let { file(context).writeText(it.copy(told = true).text()) } }
                        // commit(): the process may end in the next moment.
                        prefs.edit().putLong(KEY_DEATHS_TOLD, System.currentTimeMillis()).putInt(KEY_DEATHS_TOLD_VC, versionCode).commit()
                    }
                } catch (t: Throwable) {
                    // An Error here would end the process before the core is reached, at every start.
                    Log.w(TAG, "not reported: ${t.javaClass.simpleName}: ${t.message}")
                }
            }, "core-load-report").apply { start() }
            val from = SystemClock.elapsedRealtime()
            while (sending.isAlive) {
                val waited = SystemClock.elapsedRealtime() - from
                if (waited >= WAIT_MS || (waited >= WAIT_VPN_MS && BoxService.globalStatus.value == Status.Starting)) break
                sending.join(250)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "not reported: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * The core is loaded and set up, or has failed with an exception; or the process is about to end with a report of its own
     * (JavaCrashReport, ExitReasons.markSelfRestart).
     */
    fun done(context: Context) {
        synchronized(lock) { runCatching { file(context).delete() } }
    }

    /**
     * The core has just loaded: when Android 11+ remembers that it gave up in earlier starts, this device is one the update
     * cured (or one where it happens now and then), and that is told once. Older Androids keep no such record.
     */
    fun reportEarlierGiveUps(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val ends = giveUps(ExitReasons.recent(context), prefs.getLong(KEY_GIVE_UPS_TOLD, 0L))
            if (ends.isEmpty()) return
            val text = earlierReport(ends, device(context))
            Thread({
                try {
                    if (CrashUpload.post(text, "", "exit")) {
                        prefs.edit().putLong(KEY_GIVE_UPS_TOLD, ends.maxOf { it.timestamp }).apply()
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "earlier ends not reported: ${t.javaClass.simpleName}: ${t.message}")
                }
            }, "core-load-report").start()
        } catch (t: Throwable) {
            Log.w(TAG, "earlier ends not reported: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    internal fun giveUps(exits: List<ExitReasons.Exit>, toldAt: Long): List<ExitReasons.Exit> =
        exits.filter { it.reason == ApplicationExitInfo.REASON_EXIT_SELF && it.status == GO_GAVE_UP && it.timestamp > toldAt }

    /**
     * The analyzer on bell reads it as an exit report: the first line makes the group (CRASH, so that it counts as ours, not
     * as Android ending the app), the first word of the description its variant.
     */
    internal fun report(mark: Mark, device: String, exits: List<String>): String = buildString {
        append("app-exit reason=CRASH importance=loading-core\n")
        append("exit time=").append(iso(mark.lastAt)).append(" reason=CRASH status=0 importance=loading-core pss=0kB rss=0kB")
            .append(" description=core-load the process ended ").append(mark.starts)
            .append(" times in a row while the core (libbox.so) was being loaded, first at ").append(iso(mark.firstAt)).append('\n')
        append("Seen by a mark on the disk: such an end leaves no dump, no tombstone and no Java exception. A core that gives up")
            .append(" while it is loaded looks like this, and so does a TV that is switched off or a process killed in these seconds.\n")
        append(device).append('\n')
        exits.forEach { append("android's record: ").append(it).append('\n') }
    }

    /** Its reason is not Android's EXIT_SELF: the analyzer takes that word for a OnePlus habit. */
    internal fun earlierReport(ends: List<ExitReasons.Exit>, device: String): String = buildString {
        val newest = ends.maxBy { it.timestamp }
        append("app-exit reason=GAVE_UP importance=loaded-again\n")
        append("exit time=").append(iso(newest.timestamp)).append(" reason=GAVE_UP status=").append(newest.status)
            .append(" importance=loaded-again pss=").append(newest.pssKb).append("kB rss=").append(newest.rssKb).append("kB")
            .append(" description=core-loads-again it has loaded in this start; before, the process had ended itself with code ")
            .append(GO_GAVE_UP).append(' ').append(ends.size).append(" times (Android keeps the last 16), first at ")
            .append(iso(ends.minOf { it.timestamp })).append('\n')
        append(device).append('\n')
    }

    private fun device(context: Context): String {
        val memory = runCatching {
            context.getSystemService(ActivityManager::class.java)?.let(ExitReasons::device)
        }.getOrNull() ?: "device ram=?"
        val kernel = runCatching { android.system.Os.uname().release }.getOrNull()
        return "$memory\nkernel=$kernel firmware=${Build.FINGERPRINT} abis=${Build.SUPPORTED_ABIS.joinToString(",")}"
    }

    private fun iso(time: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(time))
}
