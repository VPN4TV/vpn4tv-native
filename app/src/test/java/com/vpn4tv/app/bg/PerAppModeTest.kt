package com.vpn4tv.app.bg

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerAppModeTest {
    @Test
    fun `only the chosen with nothing chosen does not shape the tunnel`() {
        assertFalse(PerAppMode.runs(enabled = true, onlyChosen = true, chosen = 0))
    }

    @Test
    fun `only the chosen with an app chosen does`() {
        assertTrue(PerAppMode.runs(enabled = true, onlyChosen = true, chosen = 1))
    }

    @Test
    fun `all but the chosen runs with an empty list too`() {
        assertTrue(PerAppMode.runs(enabled = true, onlyChosen = false, chosen = 0))
        assertTrue(PerAppMode.runs(enabled = true, onlyChosen = false, chosen = 3))
    }

    @Test
    fun `the list switched off never runs`() {
        assertFalse(PerAppMode.runs(enabled = false, onlyChosen = true, chosen = 2))
        assertFalse(PerAppMode.runs(enabled = false, onlyChosen = false, chosen = 2))
    }
}
