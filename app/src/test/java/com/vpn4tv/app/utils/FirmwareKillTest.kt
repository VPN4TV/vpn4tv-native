package com.vpn4tv.app.utils

import android.app.ActivityManager.RunningAppProcessInfo
import android.app.ApplicationExitInfo
import com.vpn4tv.app.bg.RussiaDirectRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/**
 * A firmware's task killer in Android's exit record: the Russia-direct crash guard does not count it, and "Send to
 * support" names it (reports M96RJ5 and LS39HL, 2026-12-03: TCL's guard killed one TV's VPN 25 times).
 */
class FirmwareKillTest {
    private val fgs = RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE

    // M96RJ5's TV: 2026-12-03T08:20:55Z, the VPN up a minute; 7 s later its restart, killed at once.
    private val tcl = ExitReasons.Exit(1_796_286_055_000L, ApplicationExitInfo.REASON_SIGNALED, 9, fgs, 158_426, 213_044, "tguard-kill")
    private val tclRestart = ExitReasons.Exit(1_796_286_062_000L, ApplicationExitInfo.REASON_SIGNALED, 9, fgs, 0, 0, "tguard-kill")

    @Test
    fun theFirmwaresKillersAreKnownByTheirDescription() {
        assertEquals("TCL's guard", ExitReasons.firmwareKiller("tguard-kill"))
        assertEquals("Xiaomi's one-button clean", ExitReasons.firmwareKiller("OneKeyClean"))
        assertEquals("Xiaomi's cleaner", ExitReasons.firmwareKiller("GarbageClean"))
        assertEquals("the ColorOS guard", ExitReasons.firmwareKiller("[UNKNOWN] stop com.vpn4tv.hiddify due to o-stop(2)"))
        assertEquals("the ColorOS guard", ExitReasons.firmwareKiller("o-kill(40)"))
        // Memory managers are not: what the app holds is their cause.
        assertNull(ExitReasons.firmwareKiller("iAwareR[LowMem](service)"))
        assertNull(ExitReasons.firmwareKiller("MemoryLimiter:AnonSwap"))
        assertNull(ExitReasons.firmwareKiller("echo-stop(2)"))
        assertNull(ExitReasons.firmwareKiller(null))
    }

    @Test
    fun aKillIsTheFirmwaresOnlyBySignalOrOther() {
        assertEquals("TCL's guard (\"tguard-kill\") at 2026-12-03T08:20:55Z", ExitReasons.firmwareKill(tcl))
        assertNull(ExitReasons.firmwareKill(tcl.copy(selfRestart = true)))
        assertNull(ExitReasons.firmwareKill(tcl.copy(reason = ApplicationExitInfo.REASON_CRASH_NATIVE)))
        assertNull(ExitReasons.firmwareKill(tcl.copy(description = null)))
        assertNull(ExitReasons.firmwareKill(null))
    }

    @Test
    fun theProcessThatRanThenEndedWithTheFirstExitAfter() {
        val newestFirst = listOf(tclRestart, tcl)
        assertEquals(tcl, ExitReasons.firstSince(newestFirst, tcl.timestamp - 56_000))
        assertEquals(tclRestart, ExitReasons.firstSince(newestFirst, tcl.timestamp + 1))
        assertNull(ExitReasons.firstSince(newestFirst, tclRestart.timestamp + 1))
    }

    @Test
    fun theReportNamesWhoEndedIt() {
        val clock: (Long) -> String = { "12-03 08:20:55" }
        assertEquals(
            "12-03 08:20:55 SIGNALED 9, foreground-service(125), 154 MB, \"tguard-kill\" — TCL's guard",
            ExitReasons.reportLine(tcl, clock),
        )
        val lmk = ExitReasons.Exit(1L, ApplicationExitInfo.REASON_LOW_MEMORY, 0, fgs, 90_000, 0, null)
        assertEquals("12-03 08:20:55 LOW_MEMORY, foreground-service(125), 87 MB — Android, for memory", ExitReasons.reportLine(lmk, clock))
        // Signal 9 with no words: nobody is named.
        assertEquals(
            "12-03 08:20:55 SIGNALED 9, foreground-service(125), 154 MB",
            ExitReasons.reportLine(tcl.copy(description = null), clock),
        )
        assertEquals("the app restarted itself (its watchdog)", ExitReasons.whoEnded(tcl.copy(selfRestart = true)))
    }

    @Test
    fun thePreviousRunGetsAndroidsRecordOfItsEnd() {
        val utc = TimeZone.getTimeZone("UTC")
        val run = listOf(
            "run began: 12-03 11:19:47, app 5.7.0 (57000), process 3982",
            "written: 12-03 11:20:04 (1796286004959)",
            "vpn: on, started at 12-03 11:19:59",
            "— ended: the app's process ended with the VPN on (the system, a cleaner or a crash ended it). —",
        )
        assertEquals(
            run + ("— Android's record of that end: 2026-12-03 08:20:55 SIGNALED 9, foreground-service(125), 154 MB, " +
                "\"tguard-kill\" — TCL's guard —"),
            SupportReport.withItsEnd(run, listOf(tclRestart, tcl), utc),
        )
        // The device restarted: its record says nothing of this run.
        val restarted = run.dropLast(1) + "— ended: the device restarted with the VPN on. —"
        assertEquals(restarted, SupportReport.withItsEnd(restarted, listOf(tcl), utc))
        assertEquals(run, SupportReport.withItsEnd(run, emptyList(), utc))
    }

    @Test
    fun theGuardsMarkSaysWhenItWasSet() {
        val mark = RussiaDirectRuntime.readMark(RussiaDirectRuntime.markOf("57100:abc", 1_796_045_337_903L, 1_796_285_999_000L))
        assertEquals(RussiaDirectRuntime.Mark("57100:abc", 1_796_045_337_903L, 1_796_285_999_000L), mark)
        // 5.7.0's mark: the key alone.
        assertEquals(RussiaDirectRuntime.Mark("57000:abc", null, null), RussiaDirectRuntime.readMark("57000:abc"))
        assertTrue(ExitReasons.firmwareKill(ExitReasons.firstSince(listOf(tcl), mark.armedAt!!)) != null)
    }
}
