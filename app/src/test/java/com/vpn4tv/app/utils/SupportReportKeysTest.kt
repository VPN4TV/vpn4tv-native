package com.vpn4tv.app.utils

import org.junit.Assert.assertEquals
import org.junit.Test

/** The report's key line: source, the label of our servers' names and their short names (owner, 2026-12-04). */
class SupportReportKeysTest {
    @Test
    fun ourKeyGivesItsLabelAndServers() {
        val tags = listOf("auto", "DE11 · 000831", "DE11N · 000831", "EE13H hy2 · 000831", "EE13T h3 · 000831", "EE13T · 000831", "direct")
        assertEquals(
            "key \"VPN4TV Premium\" (selected): source: bot; label 000831; servers: DE11 DE11N EE13H EE13T",
            SupportReport.keyLine("VPN4TV Premium", "bot", tags, selected = true),
        )
    }

    @Test
    fun ownKeyHasNoLabel() {
        assertEquals(
            "key \"My VPN\": source: own; label none",
            SupportReport.keyLine("My VPN", "own", listOf("NL 1", "auto"), selected = false),
        )
    }

    @Test
    fun playKeyCarriesItsOrder() {
        assertEquals(
            "key \"VPN4TV Premium\": source: play (order GPA.1-2); label 123456; servers: US11",
            SupportReport.keyLine("VPN4TV Premium", "play (order GPA.1-2)", listOf("US11 · 123456"), selected = false),
        )
    }
}
