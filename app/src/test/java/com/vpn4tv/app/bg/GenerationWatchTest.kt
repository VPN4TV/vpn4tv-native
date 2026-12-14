package com.vpn4tv.app.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GenerationWatchTest {
    /** Time by hand: tasks run when [advance] reaches them, in order. */
    private class Clock {
        var now = 0L
        private val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        fun schedule(delayMs: Long, action: () -> Unit) { tasks += (now + delayMs) to action }
        fun advance(ms: Long) {
            val until = now + ms
            while (true) {
                val next = tasks.filter { it.first <= until }.minByOrNull { it.first } ?: break
                tasks.remove(next)
                now = next.first
                next.second()
            }
            now = until
        }
    }

    private class Rig(spreadWait: Long = 0) {
        val clock = Clock()
        var server: GenerationWatch.Answer? = GenerationWatch.Answer(1, 120_000)
        val known = mutableMapOf(7L to 1L)
        var comes = true
        /** What the key's own download carries after a refresh; null: the server's number. */
        var carried: Long? = null
        val asked = mutableListOf<Long>()
        val refreshed = mutableListOf<Pair<Long, Long>>()
        val watch = GenerationWatch(
            schedule = clock::schedule,
            random = { spreadWait.coerceAtMost(it) },
            ask = { asked += clock.now; server },
            known = { known.toMap() },
            refresh = { id ->
                refreshed += id to clock.now
                if (comes) known[id] = carried ?: server!!.generation
                comes
            },
            pollMs = { 240_000 },
            now = { clock.now },
        )
    }

    @Test fun `the answer is a number and a spread`() {
        val answer = GenerationWatch.parse("12\nspread=90\n")
        assertNotNull(answer)
        assertEquals(12L, answer!!.generation)
        assertEquals(90_000L, answer.spreadMs)
    }

    @Test fun `without a spread it is two minutes, and a huge one is cut`() {
        assertEquals(120_000L, GenerationWatch.parse("3")!!.spreadMs)
        assertEquals(600_000L, GenerationWatch.parse("3\nspread=86400")!!.spreadMs)
        assertEquals(120_000L, GenerationWatch.parse("3\nspread=-5")!!.spreadMs)
    }

    @Test fun `what is not a number is no answer`() {
        for (text in listOf("", "\n", "abc", "<html>", "-1", "1.5", "12 34", "9999999999999999999999", "spread=120")) {
            assertNull(text, GenerationWatch.parse(text))
        }
    }

    @Test fun `the same number changes nothing`() {
        val rig = Rig()
        rig.watch.start()
        rig.clock.advance(1_000_000)
        assertEquals(4, rig.asked.size)
        assertEquals(emptyList<Pair<Long, Long>>(), rig.refreshed)
    }

    @Test fun `a greater number refreshes the key once, after a part of the spread`() {
        val rig = Rig(spreadWait = 37_000)
        rig.watch.start()
        rig.server = GenerationWatch.Answer(2, 120_000)
        rig.clock.advance(1_000_000)
        assertEquals(listOf(7L to 277_000L), rig.refreshed)
        assertEquals(2L, rig.known[7L])
    }

    @Test fun `a smaller number and no answer change nothing`() {
        val rig = Rig()
        rig.known[7L] = 5
        rig.server = GenerationWatch.Answer(4, 120_000)
        rig.watch.start()
        rig.clock.advance(500_000)
        rig.server = null
        rig.clock.advance(500_000)
        assertEquals(emptyList<Pair<Long, Long>>(), rig.refreshed)
    }

    @Test fun `a download that fails is tried again with a growing pause`() {
        val rig = Rig()
        rig.comes = false
        rig.server = GenerationWatch.Answer(2, 0)
        rig.watch.start()
        // Polls every 240 s: the first try at 240 s; the pauses after it are 60 s, 120 s, 300 s, 600 s, 1800 s,
        // so the next tries come with the polls at 480, 720, 1200 and 1920 s, and none before 3720 s.
        rig.clock.advance(3_600_000)
        assertEquals(listOf(240_000L, 480_000L, 720_000L, 1_200_000L, 1_920_000L), rig.refreshed.map { it.second })
        rig.comes = true
        rig.clock.advance(400_000)
        assertEquals(6, rig.refreshed.size)
        rig.clock.advance(2_000_000)
        assertEquals(6, rig.refreshed.size)
    }

    @Test fun `a refresh that came is not repeated for a key that still carries the old number`() {
        val rig = Rig()
        rig.carried = 1
        rig.server = GenerationWatch.Answer(2, 0)
        rig.watch.start()
        rig.clock.advance(2_000_000)
        assertEquals(1, rig.refreshed.size)
        // The next generation is a new call.
        rig.server = GenerationWatch.Answer(3, 0)
        rig.clock.advance(300_000)
        assertEquals(2, rig.refreshed.size)
    }

    @Test fun `each key of our server is refreshed, a key without a number takes no part`() {
        val rig = Rig()
        rig.known[8L] = 1
        rig.server = GenerationWatch.Answer(2, 0)
        rig.watch.start()
        rig.clock.advance(300_000)
        assertEquals(setOf(7L, 8L), rig.refreshed.map { it.first }.toSet())
    }

    @Test fun `with no key that carries a number nobody is asked`() {
        val rig = Rig()
        rig.known.clear()
        rig.watch.start()
        rig.clock.advance(1_000_000)
        assertEquals(emptyList<Long>(), rig.asked)
    }

    @Test fun `a refresh under way is not started again by the next poll`() {
        val rig = Rig(spreadWait = 500_000)
        rig.server = GenerationWatch.Answer(2, 600_000)
        rig.watch.start()
        rig.clock.advance(700_000)
        assertEquals(0, rig.refreshed.size)
        rig.clock.advance(100_000)
        assertEquals(1, rig.refreshed.size)
    }

    @Test fun `the tags of a config`() {
        val config = """{"outbounds":[{"type":"selector","tag":"select"},{"type":"vless","tag":"DE10"},{"type":"direct"}]}"""
        assertEquals(setOf("select", "DE10"), GenerationPoller.serverTags(config))
        assertEquals(emptySet<String>(), GenerationPoller.serverTags("not json"))
    }
}
