package com.vpn4tv.app.utils

import com.vpn4tv.app.utils.OtherVpnApps.App
import org.junit.Assert.assertEquals
import org.junit.Test

/** The names under «VPN отключён системой»: who else on the device can be a VPN (report G6M9L4, 2026-12-10). */
class OtherVpnAppsTest {
    @Test
    fun noneWhenThereAreNoOthers() {
        assertEquals(emptyList<String>(), OtherVpnApps.names(emptyList()))
    }

    @Test
    fun onlyTheAllowedOnesWhenAndroidNamesAny() {
        val apps = listOf(
            App("Secure Wi-Fi", "com.samsung.android.fast", system = true, allowed = true),
            App("Some Browser", "org.browser", system = false, allowed = false),
            App("AdGuard", "com.adguard.android", system = false, allowed = true),
        )
        assertEquals(listOf("AdGuard", "Secure Wi-Fi"), OtherVpnApps.names(apps))
    }

    @Test
    fun everyCandidateWhenNoneIsKnownToBeAllowed() {
        val apps = listOf(
            App("Secure Wi-Fi", "com.samsung.android.fast", system = true, allowed = null),
            App("Some Browser", "org.browser", system = false, allowed = false),
            App("adguard", "com.adguard.android", system = false, allowed = null),
        )
        assertEquals(listOf("adguard", "Some Browser", "Secure Wi-Fi"), OtherVpnApps.names(apps))
    }

    @Test
    fun oddLabels() {
        val apps = listOf(
            App("Line one\nline  two", "a.b", system = false, allowed = null),
            App("", "c.d", system = false, allowed = null),
            App("  ", "e.f", system = false, allowed = null),
        )
        assertEquals(listOf("c.d", "e.f", "Line one line two"), OtherVpnApps.names(apps))
    }

    @Test
    fun longListIsCut() {
        val apps = (1..8).map { App("App $it", "p.a$it", system = false, allowed = null) }
        assertEquals(listOf("App 1", "App 2", "App 3", "App 4", "App 5", "…"), OtherVpnApps.names(apps))
    }
}
