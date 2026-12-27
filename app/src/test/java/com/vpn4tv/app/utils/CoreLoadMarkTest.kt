package com.vpn4tv.app.utils

import android.app.ActivityManager.RunningAppProcessInfo
import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The report on a process that ends while the core is being loaded (5.3.0 to 5.8.7 on a part of 32-bit TVs). */
class CoreLoadMarkTest {
    private val at = 1_798_390_530_000L // 2026-12-27T16:55:30Z

    /** One start of the app: what [CoreLoadMark.begin] and [CoreLoadMark.done] do with the mark on the disk. */
    private class Tv(private val sends: Boolean = true) {
        var disk: String? = null
        var reports = 0
        private var toldAt = 0L
        private var toldVersion = 0
        fun start(versionCode: Int, now: Long, loads: Boolean) {
            val found = disk?.let(CoreLoadMark::parse)
            if (CoreLoadMark.due(found, versionCode, toldAt, toldVersion, now) && sends) {
                reports++
                toldAt = now
                toldVersion = versionCode
                disk = found!!.copy(told = true).text()
            }
            disk = CoreLoadMark.next(disk?.let(CoreLoadMark::parse), versionCode, now).text()
            if (loads) disk = null
        }
    }

    @Test
    fun theThirdStartTellsOfTwoDeathsAndOnlyOnce() {
        val tv = Tv()
        tv.start(58800, at, loads = false)
        tv.start(58800, at + 1000, loads = false)
        assertEquals(0, tv.reports)
        repeat(50) { tv.start(58800, at + 2000 + it, loads = false) }
        assertEquals(1, tv.reports)
    }

    @Test
    fun oneInterruptedStartIsNothing() {
        val tv = Tv()
        repeat(5) {
            tv.start(58800, at, loads = false)
            tv.start(58800, at, loads = true)
        }
        assertEquals(0, tv.reports)
        assertNull(tv.disk)
    }

    @Test
    fun aReportThatDidNotGoIsTriedAgain() {
        val offline = Tv(sends = false)
        repeat(4) { offline.start(58800, at, loads = false) }
        assertTrue(CoreLoadMark.due(CoreLoadMark.parse(offline.disk!!), 58800, 0L, 0, at))
    }

    @Test
    fun aTvThatDiesNowAndThenTellsOnceADay() {
        val day = CoreLoadMark.EVERY_MS
        val tv = Tv()
        // Every third start loads, a start every ten seconds, for a day.
        for (i in 0 until (day / 10_000).toInt()) tv.start(58800, at + i * 10_000L, loads = i % 3 == 2)
        assertEquals(1, tv.reports)
        repeat(3) { tv.start(58800, at + day + 60_000 + it, loads = false) }
        assertEquals(2, tv.reports)
        // A clock that was set back does not silence it for ever.
        assertTrue(CoreLoadMark.due(CoreLoadMark.Mark(58800, 2, at, at, told = false), 58800, toldAt = at + 400 * day, toldVersion = 58800, now = at))
    }

    @Test
    fun aNewVersionThatDiesAsWellIsHeardAtOnce() {
        val tv = Tv()
        repeat(3) { tv.start(58800, at, loads = false) }
        assertEquals(1, tv.reports)
        tv.start(58900, at + 5_000, loads = false)
        assertEquals(CoreLoadMark.Mark(58900, 1, at + 5_000, at + 5_000, told = false), CoreLoadMark.parse(tv.disk!!))
        tv.start(58900, at + 6_000, loads = false)
        assertEquals(1, tv.reports)
        tv.start(58900, at + 7_000, loads = false)
        assertEquals(2, tv.reports)
    }

    @Test
    fun endsFarApartAreNotInARow() {
        val day = CoreLoadMark.EVERY_MS
        val boots = Tv()
        // Ended by something at boot, day after day.
        repeat(10) { boots.start(58800, at + it * day, loads = false) }
        assertEquals(0, boots.reports)
        // The user tries twice, gives up, and comes back in the evening: that start tells.
        val tries = Tv()
        tries.start(58800, at, loads = false)
        tries.start(58800, at + 60_000, loads = false)
        tries.start(58800, at + 8 * 60 * 60_000L, loads = false)
        assertEquals(1, tries.reports)
        // What has been told stays told while the core does not load.
        assertTrue(CoreLoadMark.parse(tries.disk!!)!!.told)
    }

    @Test
    fun anEndAndroidExplainsIsNotTheCores() {
        fun end(reason: Int, status: Int = 0, selfRestart: Boolean = false) =
            ExitReasons.Exit(at, reason, status, RunningAppProcessInfo.IMPORTANCE_FOREGROUND, 0, 0, null, selfRestart)
        for (own in listOf(
            end(ApplicationExitInfo.REASON_EXIT_SELF, 2), end(ApplicationExitInfo.REASON_CRASH_NATIVE, 11),
            end(ApplicationExitInfo.REASON_SIGNALED, 11), end(ApplicationExitInfo.REASON_SIGNALED, 31), end(ApplicationExitInfo.REASON_UNKNOWN),
        )) assertFalse(own.toString(), CoreLoadMark.explained(own))
        for (other in listOf(
            end(ApplicationExitInfo.REASON_LOW_MEMORY), end(ApplicationExitInfo.REASON_SIGNALED, 9), end(ApplicationExitInfo.REASON_USER_REQUESTED),
            end(ApplicationExitInfo.REASON_CRASH), end(ApplicationExitInfo.REASON_ANR), end(ApplicationExitInfo.REASON_OTHER),
            end(16 /* PACKAGE_UPDATED */), end(ApplicationExitInfo.REASON_EXIT_SELF, 2, selfRestart = true),
        )) assertTrue(other.toString(), CoreLoadMark.explained(other))
        // Android 10 and older, or no record: nothing explains it.
        assertFalse(CoreLoadMark.explained(null))
    }

    @Test
    fun onlyAWholeMarkIsRead() {
        val mark = CoreLoadMark.Mark(58800, 3, at, at + 5, told = true)
        assertEquals(mark, CoreLoadMark.parse(mark.text()))
        assertEquals(mark, CoreLoadMark.parse(mark.text() + "\n"))
        for (broken in listOf("", "58800", "58800 3 1798390530000", "58800 0 1 1 0", "58800 -1 1 1 0", "x 1 1 1 0", "58800 1 1 1 2", "58800 1 1 1 0 0")) {
            assertNull(broken, CoreLoadMark.parse(broken))
        }
        assertFalse(CoreLoadMark.due(null, 58800, 0L, 0, at))
    }

    @Test
    fun theReportIsAnExitReportOfOurs() {
        val text = CoreLoadMark.report(
            CoreLoadMark.Mark(58800, 3, at, at + 2_000, told = false),
            "device ram=1024MB avail=300MB threshold=100MB low=false abi=armeabi-v7a\nkernel=4.9.37_s5 firmware=x abis=armeabi-v7a",
            listOf("exit time=2026-12-27T16:55:31Z reason=EXIT_SELF status=2 importance=foreground(100) pss=0kB rss=0kB"),
        )
        val lines = text.trimEnd().split('\n')
        // What crashlib.py on bell takes its group from.
        assertEquals("app-exit reason=CRASH importance=loading-core", lines[0])
        assertTrue(lines[1], lines[1].startsWith("exit time=2026-12-27T16:55:32Z reason=CRASH status=0 importance=loading-core "))
        assertTrue(lines[1], Regex(""" description=core-load the process ended 3 times in a row .*first at 2026-12-27T16:55:30Z$""").containsMatchIn(lines[1]))
        assertTrue(text, "kernel=4.9.37_s5" in text)
        assertEquals("android's record: exit time=2026-12-27T16:55:31Z reason=EXIT_SELF status=2 importance=foreground(100) pss=0kB rss=0kB", lines.last())
    }

    @Test
    fun aCoreThatLoadsAgainTellsOfItsEarlierEndsOnce() {
        fun exit(time: Long, reason: Int, status: Int) =
            ExitReasons.Exit(time, reason, status, RunningAppProcessInfo.IMPORTANCE_FOREGROUND, 40_000, 90_000, null)
        val exits = listOf(
            exit(at + 9_000, 16 /* PACKAGE_UPDATED */, 0),
            exit(at + 2_000, ApplicationExitInfo.REASON_EXIT_SELF, 2),
            exit(at + 1_000, ApplicationExitInfo.REASON_EXIT_SELF, 2),
            // The app's own way out and a kill are something else.
            exit(at + 500, ApplicationExitInfo.REASON_EXIT_SELF, 0),
            exit(at, ApplicationExitInfo.REASON_SIGNALED, 9),
        )
        val ends = CoreLoadMark.giveUps(exits, toldAt = 0L)
        assertEquals(listOf(at + 2_000, at + 1_000), ends.map { it.timestamp })
        assertEquals(emptyList<ExitReasons.Exit>(), CoreLoadMark.giveUps(exits, toldAt = at + 2_000))
        val lines = CoreLoadMark.earlierReport(ends, "device ram=1024MB\nkernel=5.10.66_s5").trimEnd().split('\n')
        assertEquals("app-exit reason=GAVE_UP importance=loaded-again", lines[0])
        assertTrue(lines[1], lines[1].startsWith("exit time=2026-12-27T16:55:32Z reason=GAVE_UP status=2 importance=loaded-again "))
        assertTrue(lines[1], " description=core-loads-again " in lines[1] && "2 times" in lines[1] && lines[1].endsWith("first at 2026-12-27T16:55:31Z"))
        assertEquals("kernel=5.10.66_s5", lines.last())
    }

    @Test
    fun sendToSupportNamesIt() {
        val gaveUp = ExitReasons.Exit(at, ApplicationExitInfo.REASON_EXIT_SELF, 2, RunningAppProcessInfo.IMPORTANCE_FOREGROUND, 40_960, 0, null)
        assertEquals("t EXIT_SELF 2, foreground(100), 40 MB — the core gave up, most likely while it was being loaded", ExitReasons.reportLine(gaveUp) { "t" })
        assertEquals("the app ended itself", ExitReasons.whoEnded(gaveUp.copy(status = 0)))
    }
}
