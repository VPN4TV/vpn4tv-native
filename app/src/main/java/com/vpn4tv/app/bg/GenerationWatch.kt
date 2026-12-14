package com.vpn4tv.app.bg

/**
 * «Download the key now»: our key server's generation number, asked for while the app runs.
 *
 * Why: on 2026-12-14 four servers were taken out of every key at 09:32 UTC, and devices
 * left them only as their keys' own refresh came round, hours later. The key server now
 * has one number for all subscribers, the generation, which grows whenever it changes the
 * keys for a reason that cannot wait: `GET /gen` on it and on its mirror answers with the
 * number and `spread=<seconds>` on two lines, and a key's download carries the number it
 * was made for in `x-vpn4tv-gen`.
 *
 * So each key of our server remembers the number of its last download ([known]), and
 * every [pollMs] the server is asked ([ask]: past the VPN, a short wait, the mirror next;
 * any failure is no answer and is passed over). A number greater than a key remembers
 * means that key is downloaded and put into effect ([refresh]), after a wait of a random
 * part of `spread` so that the devices do not all come at once. A download that fails is
 * tried again with a growing pause ([RETRY_MS]), not at every poll. A number that is not
 * greater, or an answer that is not a number, changes nothing. A key whose download
 * carried no number does not take part, and with no such key nobody is asked.
 *
 * A refresh that came for a number is not repeated for it, whatever number its own
 * download carried: a server that answers `/gen` ahead of its keys would otherwise be
 * asked for the key at every poll.
 */
internal class GenerationWatch(
    private val schedule: (delayMs: Long, action: () -> Unit) -> Unit,
    /** A random wait in `0..untilMs`. */
    private val random: (untilMs: Long) -> Long,
    private val ask: () -> Answer?,
    /** The keys of our server: id → the number its last download carried. */
    private val known: () -> Map<Long, Long>,
    /** Download the key past the VPN and put it into effect; whether the download came. */
    private val refresh: (profileId: Long) -> Boolean,
    private val pollMs: () -> Long = { POLL_MIN_MS + (Math.random() * (POLL_MAX_MS - POLL_MIN_MS)).toLong() },
    private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    class Answer(val generation: Long, val spreadMs: Long)

    private class Key {
        /** The number a refresh is under way or has come for. */
        var handled = 0L
        var pending = false
        var failures = 0
        var notBefore = 0L
    }

    private val keys = mutableMapOf<Long, Key>()

    fun start() = schedule(pollMs()) { poll() }

    private fun poll() {
        try {
            look()
        } finally {
            schedule(pollMs()) { poll() }
        }
    }

    private fun look() {
        val remembered = known()
        synchronized(this) { keys.keys.retainAll(remembered.keys) }
        if (remembered.isEmpty()) return
        val answer = ask() ?: return
        for ((id, number) in remembered) {
            val due = synchronized(this) {
                val key = keys.getOrPut(id) { Key() }
                when {
                    answer.generation <= number || answer.generation <= key.handled && key.failures == 0 -> false
                    key.pending || now() < key.notBefore -> false
                    else -> {
                        key.pending = true
                        true
                    }
                }
            }
            if (due) schedule(random(answer.spreadMs)) { fetch(id, answer.generation) }
        }
    }

    private fun fetch(id: Long, generation: Long) {
        val came = try {
            refresh(id)
        } catch (_: Throwable) {
            false
        }
        synchronized(this) {
            val key = keys[id] ?: return
            key.pending = false
            key.handled = generation
            if (came) {
                key.failures = 0
                key.notBefore = 0
            } else {
                key.notBefore = now() + RETRY_MS[key.failures.coerceAtMost(RETRY_MS.size - 1)]
                key.failures++
            }
        }
    }

    companion object {
        const val POLL_MIN_MS = 180_000L
        const val POLL_MAX_MS = 300_000L
        const val DEFAULT_SPREAD_MS = 120_000L
        private const val MAX_SPREAD_MS = 600_000L

        /** The pause before the next try of a download that failed: grows, then stays at half an hour. */
        val RETRY_MS = longArrayOf(60_000, 120_000, 300_000, 600_000, 1_800_000)

        /**
         * The answer of `/gen`: a whole number on the first line, `spread=<seconds>` on a
         * later one (120 s without it). Anything else is no answer.
         */
        fun parse(text: String): Answer? {
            val lines = text.trim().lines().map { it.trim() }
            val first = lines.firstOrNull() ?: return null
            if (first.isEmpty() || first.length > 18 || !first.all { it in '0'..'9' }) return null
            val generation = first.toLong()
            val spread = lines.drop(1).firstNotNullOfOrNull { line ->
                line.removePrefix("spread=").takeIf { it != line }?.toLongOrNull()
            }
            val spreadMs = if (spread == null || spread < 0) DEFAULT_SPREAD_MS else (spread * 1000).coerceAtMost(MAX_SPREAD_MS)
            return Answer(generation, spreadMs)
        }
    }
}
