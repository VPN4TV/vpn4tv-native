package com.vpn4tv.app.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class OwnTrafficTest {
    private fun mark(minute: Double, bytes: Long) = OwnTraffic.Mark((minute * 60_000).toLong(), bytes)

    @Test
    fun theReportSaysHowMuchWentSinceTheStartAndMinuteByMinute() {
        val first = mark(10.0, 1_000_000)
        assertEquals(
            "traffic: 12.4 MB since the start 2 min ago; per minute, the newest first: 0.00 12.3 0.05",
            OwnTraffic.line(first, listOf(first, mark(11.0, 1_050_000), mark(12.0, 13_350_000), mark(12.5, 13_351_000))),
        )
        assertEquals(
            "traffic: 0.02 MB since the start 0 min ago; per minute, the newest first: 0.02",
            OwnTraffic.line(first, listOf(first, mark(10.2, 1_020_000))),
        )
    }
}
