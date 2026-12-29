package com.vpn4tv.app.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How long a start may take, and the one more try the app makes by itself. */
class StartAgainTest {
    private val minute = 60_000L

    @Test
    fun aTvJustSwitchedOnGetsMoreTime() {
        assertEquals(120_000L, StartAgain.limitMs(0))
        assertEquals("the starts of the crash digest began 79 to 120 s after switching on", 120_000L, StartAgain.limitMs(100_000))
        assertEquals(120_000L, StartAgain.limitMs(5 * minute - 1))
        assertEquals(45_000L, StartAgain.limitMs(5 * minute))
        assertEquals(45_000L, StartAgain.limitMs(30L * 24 * 60 * minute))
    }

    @Test
    fun oneTryInTenMinutes() {
        assertTrue("never made one", StartAgain.allowed(sameBoot = false, last = 0, now = 3 * minute))
        assertFalse("the second start hung too", StartAgain.allowed(sameBoot = true, last = 3 * minute, now = 6 * minute))
        assertTrue(StartAgain.allowed(sameBoot = true, last = 3 * minute, now = 13 * minute))
    }

    @Test
    fun everySwitchingOnHasATryOfItsOwn() {
        // A TV hangs at the same minute after every switching on: by the clock since the boot alone this would be «just now».
        assertTrue(StartAgain.allowed(sameBoot = false, last = 3 * minute, now = 4 * minute))
        // Android 6 does not count the boots: there a clock that started anew tells.
        assertTrue(StartAgain.allowed(sameBoot = true, last = 5 * minute, now = 3 * minute))
    }

    @Test
    fun theNewProcessTriesOnlyWhenItIsAboutThatStart() {
        assertTrue(StartAgain.stillDue(due = true, sameBoot = true, at = 3 * minute, now = 3 * minute + 4_000))
        assertFalse("not asked for", StartAgain.stillDue(due = false, sameBoot = true, at = 3 * minute, now = 3 * minute + 4_000))
        assertFalse("switched off meanwhile", StartAgain.stillDue(due = true, sameBoot = false, at = 3 * minute, now = 3 * minute + 4_000))
        assertFalse("much later", StartAgain.stillDue(due = true, sameBoot = true, at = 3 * minute, now = 6 * minute))
        assertFalse("the clock started anew", StartAgain.stillDue(due = true, sameBoot = true, at = 3 * minute, now = minute))
    }
}
