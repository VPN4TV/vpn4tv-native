package com.vpn4tv.app.utils

import android.os.SystemClock
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The app's notes (SupportNotes) and the core's newest warnings and errors,
 * kept on the device's storage as well as in memory, so that "Send to support"
 * from a new run of the app still says how the run before it went and ended.
 *
 * Why: report 4DRZGU of 2026-11-25 (a NEXON X4 box, autoconnect on, the app up
 * for 0 minutes after a restart) had no journal and no notes at all: both lived
 * in the process that had ended, and what went wrong was in that one.
 *
 * files/support/run.txt is this run's record, rewritten while the run goes on:
 * within [NOTES_DELAY_MS] of a new note, within [CORE_DELAY_MS] of new core
 * lines (a TV's storage is not written every few seconds for a log that streams
 * errors), at once when the VPN starts or stops. At the next launch it becomes
 * previous-run.txt with how the run ended: the VPN off, the process gone with
 * the VPN on (the system, a cleaner or a crash ended it), or the device
 * restarted since. A process killed outright loses its last seconds only.
 *
 * Lines hold what the notes and the Logs screen hold (no keys, links or sites,
 * LogPrivacy); the report scrubs them once more before they leave.
 */
object SessionJournal {
    internal const val CORE_LINES = 150
    internal const val NOTES_DELAY_MS = 5_000L
    internal const val CORE_DELAY_MS = 60_000L
    private const val TAG = "SessionJournal"
    private const val DIR = "support"
    internal const val RUN = "run.txt"
    internal const val PREVIOUS = "previous-run.txt"

    // The record's first lines, read back at the next launch.
    private const val BEGAN = "run began: "
    private const val WRITTEN = "written: "
    private const val BOOT = "device up since: "
    private const val VPN = "vpn: "
    private const val NOTES = "— notes —"
    private const val CORE = "— the core's warnings and errors, newest last —"

    private val core = ArrayDeque<String>()
    private var dir: File? = null
    private var began = 0L
    private var vpn = "not started in this run"
    private var vpnOn = false
    private var executor: ScheduledExecutorService? = null
    private var pending: ScheduledFuture<*>? = null
    private var pendingAt = Long.MAX_VALUE

    /** At the app's launch: the last run's record becomes the previous run, this run's begins. */
    @Synchronized
    fun onLaunch(filesDir: File, now: Long = System.currentTimeMillis(), bootAt: Long = bootTime(now)) {
        val dir = File(filesDir, DIR)
        this.dir = dir
        began = now
        try {
            dir.mkdirs()
            val run = File(dir, RUN)
            if (run.exists()) {
                val lines = run.readLines()
                // A run that never started the VPN and noted nothing (the app opened and closed) leaves the
                // previous record as it is: a launch after a kill must not lose the run that was killed.
                if (!uneventful(lines)) {
                    writeAtomically(File(dir, PREVIOUS), (lines + ended(lines, now, bootAt)).joinToString("\n") + "\n")
                }
                run.delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "the last run's record not kept: ${t.message}")
        }
        if (executor == null) {
            executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "session-journal").apply { isDaemon = true } }
        }
        writeSoon(0)
    }

    internal fun uneventful(lines: List<String>): Boolean {
        val vpnLine = lines.firstOrNull { it.startsWith(VPN) } ?: return false
        if (!vpnLine.removePrefix(VPN).startsWith("not started")) return false
        val notesAt = lines.indexOf(NOTES)
        val coreAt = lines.indexOf(CORE)
        if (notesAt < 0 || coreAt < notesAt) return false
        val notes = lines.subList(notesAt + 1, coreAt)
        val coreLines = lines.subList(coreAt + 1, lines.size).filter { it.isNotBlank() }
        return notes.isEmpty() && (coreLines.isEmpty() || coreLines == listOf("(none)"))
    }

    /** How the run of [lines] ended, as the next launch sees it. */
    internal fun ended(lines: List<String>, now: Long, bootAt: Long): String {
        val written = writtenAt(lines)
        val boot = lines.firstOrNull { it.startsWith(BOOT) }?.removePrefix(BOOT)?.substringAfter("(")?.substringBefore(")")?.toLongOrNull()
        val on = lines.firstOrNull { it.startsWith(VPN) }?.removePrefix(VPN)?.startsWith("on") == true
        val restarted = boot != null && deviceRestarted(boot, bootAt)
        // Not when the process ended: the record is written after a change only, so a quiet run that went on for
        // hours ends at its last change. The analyzer read "stops at" as the moment of death (test report SFCMJ8).
        val stops = written?.let {
            " Nothing changed after ${stamp(it)}; the process ended at some moment between then and this launch, ${span(now - it)} later."
        }.orEmpty()
        return "— ended: " + when {
            on && restarted -> "the device restarted with the VPN on."
            on -> "the app's process ended with the VPN on (the system, a cleaner or a crash ended it)."
            restarted -> "the VPN was off; the device restarted since."
            else -> "the VPN was off; the app's process ended later."
        } + stops + " —"
    }

    /** When the run of [lines] last wrote its record (the wall clock, ms), or null. */
    internal fun writtenAt(lines: List<String>): Long? =
        lines.firstOrNull { it.startsWith(WRITTEN) }?.removePrefix(WRITTEN)?.substringAfter("(")?.substringBefore(")")?.toLongOrNull()

    /** A note was added: on the storage within [NOTES_DELAY_MS]. */
    fun notesChanged() = writeSoon(NOTES_DELAY_MS)

    /** The core's newest lines, as the Logs screen gets them: warnings and errors are kept. */
    fun coreLines(lines: List<String>) {
        val kept = lines.filter { problem.containsMatchIn(it) }
        if (kept.isEmpty()) return
        synchronized(this) {
            kept.forEach { core.addLast(it.take(MAX_LINE)) }
            while (core.size > CORE_LINES) core.removeFirst()
        }
        writeSoon(CORE_DELAY_MS)
    }

    /** The VPN came up ([on]) or went down: written at once, it is what the next launch reads first. */
    fun vpn(on: Boolean, how: String, now: Long = System.currentTimeMillis()) {
        synchronized(this) {
            vpnOn = on
            vpn = "${if (on) "on" else "off"}, $how at ${stamp(now)}"
        }
        writeSoon(0)
    }

    /** The previous run's record, for the report; empty when there is none. */
    @Synchronized
    fun previousRun(): List<String> = try {
        dir?.let { File(it, PREVIOUS) }?.takeIf { it.exists() }?.readLines().orEmpty()
    } catch (t: Throwable) {
        listOf("(the previous run's record not read: ${t.javaClass.simpleName})")
    }

    @Synchronized
    private fun writeSoon(delayMs: Long) {
        val executor = executor ?: return
        val at = System.currentTimeMillis() + delayMs
        if (pending != null && pendingAt <= at) return
        pending?.cancel(false)
        pendingAt = at
        pending = try {
            executor.schedule({ write() }, delayMs, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            null
        }
    }

    /** Now, on the calling thread: before the process may go (a stop, a kill the app sees coming). */
    fun writeNow() = write()

    /**
     * One write at a time: two at once (the executor's and a [writeNow]) shared run.txt.tmp, and the one
     * whose rename found no tmp deleted the record the other had just put in place (2988 rounds of 3000
     * in SessionJournalTest.twoWritesAtOnceKeepTheRecord).
     */
    private val writing = Any()

    private fun write() {
        synchronized(writing) {
            // Outside this object's lock: SupportNotes calls notesChanged holding its own.
            val notes = SupportNotes.snapshot()
            val text: String
            val file: File
            synchronized(this) {
                pending = null
                pendingAt = Long.MAX_VALUE
                file = dir?.let { File(it, RUN) } ?: return
                text = record(System.currentTimeMillis(), notes, core.toList())
            }
            try {
                writeAtomically(file, text)
            } catch (t: Throwable) {
                Log.w(TAG, "the run's record not written: ${t.message}")
            }
        }
    }

    /** The record as it goes to the storage. */
    @Synchronized
    internal fun record(now: Long, notes: List<String>, coreLines: List<String>, bootAt: Long = bootTime(now)): String {
        val app = try {
            "${com.vpn4tv.app.BuildConfig.VERSION_NAME} (${com.vpn4tv.app.BuildConfig.VERSION_CODE})"
        } catch (t: Throwable) {
            "?"
        }
        val lines = ArrayList<String>()
        lines.add("$BEGAN${stamp(began)}, app $app, process ${android.os.Process.myPid()}")
        lines.add("$WRITTEN${stamp(now)} ($now)")
        lines.add("$BOOT${stamp(bootAt)} ($bootAt)")
        lines.add("$VPN$vpn")
        lines.add(NOTES)
        lines.addAll(notes)
        lines.add(CORE)
        lines.addAll(coreLines.ifEmpty { listOf("(none)") })
        return lines.joinToString("\n") + "\n"
    }

    internal fun writeAtomically(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        // Only when the tmp is there: without it, deleting the target leaves no record at all.
        if (!tmp.renameTo(file) && tmp.exists()) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    /** For the tests. */
    @Synchronized
    internal fun reset() {
        core.clear()
        dir = null
        began = 0L
        vpn = "not started in this run"
        vpnOn = false
        pending?.cancel(false)
        pending = null
        pendingAt = Long.MAX_VALUE
    }

    // "17:44:39 ERROR[0015] …", "17:44:39 WARN …" as CommandClient writes them.
    private val problem = Regex("""^\S+ (WARN|ERROR|FATAL|PANIC)\b""")
    private const val MAX_LINE = 1000

    /** When the device booted, by the wall clock. */
    fun bootTime(now: Long = System.currentTimeMillis()): Long = now - SystemClock.elapsedRealtime()

    /**
     * The device booted again between [then] and [now], two [bootTime]s: the
     * later boot is more than a minute after the earlier one (the wall clock
     * moves by seconds between them without a restart).
     */
    fun deviceRestarted(then: Long, now: Long): Boolean = now - then > 60_000

    private fun stamp(at: Long): String = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(at))

    private fun span(ms: Long): String {
        val minutes = ms / 60_000
        return when {
            minutes < 1 -> "under a minute"
            minutes < 120 -> "$minutes min"
            minutes < 48 * 60 -> "${minutes / 60} h"
            else -> "${minutes / (24 * 60)} days"
        }
    }
}
