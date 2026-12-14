package com.vpn4tv.app.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectedProbesTest {

    /** A clock that runs only when the test says so. */
    private class Timer {
        private class Job(val at: Long, val action: () -> Unit)

        private val jobs = mutableListOf<Job>()
        var now = 0L
            private set

        fun schedule(delayMs: Long, action: () -> Unit) {
            jobs += Job(now + delayMs, action)
        }

        fun advance(ms: Long) {
            val until = now + ms
            while (true) {
                val next = jobs.filter { it.at <= until }.minByOrNull { it.at } ?: break
                jobs.remove(next)
                now = next.at
                next.action()
            }
            now = until
        }

        val waiting: Int get() = jobs.size
    }

    private val timer = Timer()
    private val asked = mutableListOf<Pair<Long, String>>()

    /** The core takes a request from [coreUpAt] on. */
    private fun probes(coreUpAt: Long = 0, attempts: Int = ConnectedProbes.ATTEMPTS) = ConnectedProbes(
        schedule = timer::schedule,
        probe = { tag ->
            asked += timer.now to tag
            timer.now >= coreUpAt
        },
        attempts = attempts,
    )

    @Test
    fun probesOnceAfterTheConnectionSettles() {
        val probes = probes()
        probes.connected("FI10T")
        timer.advance(ConnectedProbes.SETTLE_MS - 1)
        assertTrue(asked.isEmpty())
        timer.advance(1)
        assertEquals(listOf(ConnectedProbes.SETTLE_MS to "FI10T"), asked)
        timer.advance(60_000)
        assertEquals(1, asked.size)
        assertEquals(0, timer.waiting)
    }

    @Test
    fun connectionsOfOneServerWhileItWaitsAreOneProbe() {
        val probes = probes()
        probes.connected("FI10T")
        timer.advance(300)
        probes.connected("FI10T")
        timer.advance(300)
        probes.connected("FI10T")
        timer.advance(60_000)
        assertEquals(listOf(ConnectedProbes.SETTLE_MS to "FI10T"), asked)
    }

    @Test
    fun aLaterConnectionIsProbedAgain() {
        val probes = probes()
        probes.connected("FI10T")
        timer.advance(5_000)
        probes.connected("FI10T") // the connection was lost and came back
        timer.advance(5_000)
        assertEquals(listOf(700L to "FI10T", 5_700L to "FI10T"), asked)
    }

    @Test
    fun eachServerHasItsOwnProbe() {
        val probes = probes()
        probes.connected("FI10T")
        timer.advance(100)
        probes.connected("US10T")
        timer.advance(60_000)
        assertEquals(listOf(700L to "FI10T", 800L to "US10T"), asked)
    }

    @Test
    fun asksAgainUntilTheCoreTakesIt() {
        val probes = probes(coreUpAt = 3_000)
        probes.connected("FI10T")
        timer.advance(60_000)
        assertEquals(listOf(700L, 1_700L, 2_700L, 3_700L), asked.map { it.first })
        assertEquals(0, timer.waiting)
    }

    @Test
    fun givesUpOnACoreThatNeverTakesIt() {
        val probes = probes(coreUpAt = Long.MAX_VALUE, attempts = 3)
        probes.connected("FI10T")
        timer.advance(60_000)
        assertEquals(3, asked.size)
        assertEquals(0, timer.waiting)
        // Not stuck: the next connection of the same server is probed.
        probes.connected("FI10T")
        timer.advance(700)
        assertEquals(4, asked.size)
    }

    @Test
    fun aProbeThatThrowsIsAskedAgain() {
        var calls = 0
        val probes = ConnectedProbes(
            schedule = timer::schedule,
            probe = { if (++calls == 1) throw IllegalStateException("url test: invalid argument") else true },
        )
        probes.connected("FI10T")
        timer.advance(60_000)
        assertEquals(2, calls)
    }

    @Test
    fun nothingIsAskedAfterTheBridgesStopped() {
        val probes = probes(coreUpAt = 10_000)
        probes.connected("FI10T")
        timer.advance(1_800) // asked twice, the core not up yet
        assertEquals(2, asked.size)
        probes.reset()
        timer.advance(60_000)
        assertEquals(2, asked.size)
        // The bridges of the next start are served as usual.
        probes.connected("FI10T")
        timer.advance(700)
        assertEquals(3, asked.size)
    }

    @Test
    fun readsTheBridgeOutboundsOfAConfig() {
        val config = """
            {"outbounds": [
              {"type": "urltest", "tag": "auto", "outbounds": ["FI10T", "FI10"]},
              {"type": "socks", "tag": "FI10T", "server": "127.0.0.127", "server_port": 59218, "version": "5"},
              {"type": "socks", "tag": "FI10T h3", "server": "127.0.0.127", "server_port": 59219, "version": "5"},
              {"type": "socks", "tag": "someone's own proxy", "server": "192.0.2.7", "server_port": 59220},
              {"type": "vless", "tag": "FI10", "server": "127.0.0.127", "server_port": 55218},
              {"type": "socks", "tag": "", "server": "127.0.0.127", "server_port": 59221},
              {"type": "direct", "tag": "direct"}
            ]}
        """.trimIndent()
        assertEquals(
            mapOf(59218 to "FI10T", 59219 to "FI10T h3"),
            ConnectedProbes.tagsByPort(config, "127.0.0.127"),
        )
    }

    @Test
    fun aConfigThatDoesNotReadHasNoBridges() {
        assertEquals(emptyMap<Int, String>(), ConnectedProbes.tagsByPort("", "127.0.0.127"))
        assertEquals(emptyMap<Int, String>(), ConnectedProbes.tagsByPort("{", "127.0.0.127"))
        assertEquals(emptyMap<Int, String>(), ConnectedProbes.tagsByPort("{}", "127.0.0.127"))
    }
}
