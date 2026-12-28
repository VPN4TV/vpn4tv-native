package com.vpn4tv.app.converter

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class PairingCodeTest {
    private val now = 1_800_000_000_000L

    /** Settings in memory: what [PairingCode] uses of them. */
    private class Memory {
        val values = HashMap<String, Any?>()
        private lateinit var editor: SharedPreferences.Editor
        val prefs: SharedPreferences = proxy(SharedPreferences::class.java) { name, args ->
            when (name) {
                "getString", "getLong" -> values[args[0]] ?: args[1]
                "edit" -> editor
                else -> error(name)
            }
        }

        init {
            editor = proxy(SharedPreferences.Editor::class.java) { name, args ->
                when (name) {
                    "putString", "putLong" -> { values[args[0] as String] = args[1]; editor }
                    "clear" -> { values.clear(); editor }
                    "apply" -> null
                    else -> error(name)
                }
            }
        }

        private fun <T> proxy(type: Class<T>, call: (String, Array<Any?>) -> Any?): T =
            type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args -> call(method.name, args ?: emptyArray()) })!!
    }

    @Test
    fun theIdsStayForHalfAnHour() {
        val memory = Memory()
        val first = PairingCode.current(memory.prefs, now)
        assertTrue(first.digits, Regex("[0-9]{10}").matches(first.digits))
        assertEquals(36, first.uuid.length)
        assertEquals(first, PairingCode.current(memory.prefs, now))
        assertEquals(first, PairingCode.current(memory.prefs, now + PairingCode.KEPT_MS - 1))
        val next = PairingCode.current(memory.prefs, now + PairingCode.KEPT_MS)
        assertNotEquals(first.uuid, next.uuid)
        assertNotEquals(first.digits, next.digits)
    }

    @Test
    fun idsFromAClockThatWasAheadAreNotKept() {
        val memory = Memory()
        val first = PairingCode.current(memory.prefs, now + 86_400_000)
        assertNotEquals(first, PairingCode.current(memory.prefs, now))
    }

    @Test
    fun theHalfHourCountsFromTheLastTimeTheyWereSeen() {
        val memory = Memory()
        val first = PairingCode.current(memory.prefs, now)
        val later = now + PairingCode.KEPT_MS + 60_000
        PairingCode.seen(memory.prefs, first, later)
        assertEquals(first, PairingCode.current(memory.prefs, later + PairingCode.KEPT_MS - 1))
        // Ids that others have taken the place of keep nothing alive.
        PairingCode.seen(memory.prefs, PairingCode("other", "0"), later + PairingCode.KEPT_MS)
        assertNotEquals(first, PairingCode.current(memory.prefs, later + PairingCode.KEPT_MS))
    }

    @Test
    fun aKeyThatWasAddedEndsThem() {
        val memory = Memory()
        val first = PairingCode.current(memory.prefs, now)
        PairingCode.used(memory.prefs)
        // The screen is still there for a second: that does not bring them back.
        PairingCode.seen(memory.prefs, first, now)
        assertNotEquals(first, PairingCode.current(memory.prefs, now))
    }
}
