package com.vpn4tv.app.converter

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The tests hold both ends: every request comes to [calls], and the test says when it connects and what it gets. So
 * what happens first is the test's to say, not the machine's speed.
 */
class PairingPollerTest {
    private val api = "https://api/"
    private val bell = "https://bell/"
    private val nothing = """{"type":"timeout"}"""
    private val key = """{"type":"vpn_config_processed","config":["https://api/configs/1/x"]}"""
    private val name = """{"type":"user_info","data":{"first_name":"A"}}"""

    private class Call(val url: String, val connect: () -> Unit) {
        val reply = CompletableDeferred<String>()
        val letGo = CompletableDeferred<Unit>()
        fun fails() { reply.completeExceptionally(IOException("reset")) }
    }

    private val calls = Channel<Call>(Channel.UNLIMITED)
    private val working = PairingPoller.Working()

    /** Long limits unless a test is about them: 700 ms is far more than a loaded machine holds a test up. */
    private fun poller(joinMs: Long = 60_000, steadyMs: Long = 1, silentMs: Long = 60_000, pauseMs: Long = 1, longPauseMs: Long = 1) =
        PairingPoller(
            ask = { url, connected ->
                val call = Call(url, connected)
                calls.send(call)
                try {
                    call.reply.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    call.letGo.complete(Unit)
                    throw e
                }
            },
            addresses = { id -> listOf(api + id, bell + id) },
            working = working,
            joinAfterMs = joinMs, steadyAfterMs = steadyMs, silentAfterMs = silentMs, pauseMs = pauseMs, longPauseMs = longPauseMs,
        )

    private fun run(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000, block) }

    private suspend fun next(url: String): Call = calls.receive().also { assertEquals(url, it.url) }

    @Test
    fun theMainAddressThatConnectsIsAskedAlone() = run {
        val poller = poller(joinMs = 700)
        val answer = async { poller.poll("a") }
        val call = next(api + "a")
        call.connect()
        delay(900)
        assertNull("the mirror is not needed", calls.tryReceive().getOrNull())
        assertEquals(PairingLink.Connected, poller.link.value)
        call.reply.complete(nothing)
        assertEquals(PairingPoller.Answer.Nothing, answer.await())
        assertEquals(0, working.place)
    }

    @Test
    fun aSilentMainAddressIsJoinedByTheMirrorAndLetGoOfOnceThatAnswers() = run {
        val poller = poller(joinMs = 20)
        val answer = async { poller.poll("a") }
        val main = next(api + "a")
        val mirror = next(bell + "a")
        mirror.connect()
        mirror.reply.complete(nothing)
        assertEquals(PairingPoller.Answer.Nothing, answer.await())
        main.letGo.await()
        // An empty answer is an answer: from now on the mirror first, for the other id as well.
        assertEquals(1, working.place)
        val second = async { poller.poll("b") }
        next(bell + "b").reply.complete(key)
        assertTrue(second.await() is PairingPoller.Answer.Data)
    }

    @Test
    fun aSlowMainAddressIsNotGivenUp() = run {
        val answer = async { poller(joinMs = 20).poll("a") }
        val main = next(api + "a")
        val mirror = next(bell + "a")
        // It connects after the mirror has joined, and answers first.
        main.connect()
        main.reply.complete(key)
        assertTrue(answer.await() is PairingPoller.Answer.Data)
        mirror.letGo.await()
        assertEquals(0, working.place)
    }

    @Test
    fun anAddressThatFailsHandsOverAtOnce() = run {
        val answer = async { poller().poll("a") }
        next(api + "a").fails()
        next(bell + "a").reply.complete(nothing)
        assertEquals(PairingPoller.Answer.Nothing, answer.await())
        assertEquals(1, working.place)
    }

    @Test
    fun aPageOfTheNetworksOwnIsNoAnswer() = run {
        val answer = async { poller().poll("a") }
        next(api + "a").run { connect(); reply.complete("<html>Please log in</html>") }
        next(bell + "a").reply.complete(key)
        assertTrue(answer.await() is PairingPoller.Answer.Data)
    }

    @Test
    fun theMirrorThatFailedIsAskedAgainWhileTheMainAddressIsSilent() = run {
        val answer = async { poller(joinMs = 20).poll("a") }
        val main = next(api + "a")
        next(bell + "a").run { connect(); fails() }
        next(bell + "a").fails()
        next(bell + "a").run { connect(); reply.complete(key) }
        assertTrue(answer.await() is PairingPoller.Answer.Data)
        main.letGo.await()
        assertNull("one question at a time for an address", calls.tryReceive().getOrNull())
    }

    @Test
    fun theMirrorThatWorkedAndFailsIsAskedAgainWhileTheMainAddressIsSilent() = run {
        // Our server restarts while the mirror is the first to be asked (seen on an emulator, 2026-12-28).
        working.place = 1
        val answer = async { poller().poll("a") }
        next(bell + "a").run { connect(); fails() }
        val main = next(api + "a")
        next(bell + "a").run { connect(); reply.complete(key) }
        assertTrue(answer.await() is PairingPoller.Answer.Data)
        main.letGo.await()
    }

    @Test
    fun anAddressThatFailsIsLeftAloneWhileTheOtherHoldsTheQuestion() = run {
        val answer = async { poller(longPauseMs = 200).poll("a") }
        next(api + "a").fails()
        val mirror = next(bell + "a")
        mirror.connect()
        delay(600)
        assertNull(calls.tryReceive().getOrNull())
        mirror.reply.complete(nothing)
        assertEquals(PairingPoller.Answer.Nothing, answer.await())
    }

    @Test
    fun theMirrorAskedAfterAFailureIsNotAskedOnceMoreWhenItsTimeToJoinComes() = run {
        val answer = async { poller(joinMs = 300, longPauseMs = 60_000).poll("a") }
        next(api + "a").fails()
        val mirror = next(bell + "a")
        delay(600)
        assertNull(calls.tryReceive().getOrNull())
        mirror.reply.complete(nothing)
        answer.await()
    }

    @Test
    fun noAddressAnswers() = run {
        val poller = poller()
        val answer = async { poller.poll("a") }
        next(api + "a").fails()
        next(bell + "a").fails()
        assertEquals(PairingPoller.Answer.Unreachable, answer.await())
        assertEquals(PairingLink.NoConnection, poller.link.value)
    }

    @Test
    fun ourServersOwnErrorIsNotTheUsersConnection() = run {
        // Both addresses are reached and answer 502 at once, round after round, while our server restarts.
        // A long pause: after one of a millisecond the first address was asked again before the second had connected.
        val poller = poller(steadyMs = 60_000, longPauseMs = 60_000)
        repeat(3) {
            val answer = async { poller.poll("a") }
            next(api + "a").run { connect(); fails() }
            next(bell + "a").run { connect(); fails() }
            assertEquals(PairingPoller.Answer.Unreachable, answer.await())
            assertEquals(PairingLink.Connecting, poller.link.value)
        }
    }

    @Test
    fun aLongSilenceIsSaidWhileTheQuestionGoesOn() = run {
        val poller = poller(joinMs = 10, silentMs = 50)
        assertEquals(PairingLink.Connecting, poller.link.value)
        val answer = async { poller.poll("a") }
        next(api + "a")
        val mirror = next(bell + "a")
        poller.link.first { it == PairingLink.NoConnection }
        mirror.connect()
        poller.link.first { it == PairingLink.Connected }
        mirror.reply.complete(nothing)
        answer.await()
        assertEquals(PairingLink.Connected, poller.link.value)
        poller.startAnew()
        assertEquals(PairingLink.Connecting, poller.link.value)
    }

    @Test
    fun oneIdWithoutAConnectionDoesNotHideTheOthers() = run {
        val poller = poller()
        val first = launch { poller.poll("a") }
        next(api + "a").connect()
        poller.link.first { it == PairingLink.Connected }
        val second = async { poller.poll("b") }
        next(api + "b").fails()
        next(bell + "b").fails()
        assertEquals(PairingPoller.Answer.Unreachable, second.await())
        assertEquals(PairingLink.Connected, poller.link.value)
        first.cancelAndJoin()
    }

    @Test
    fun aConnectionThatComesAfterTheAnswerCountsForNothing() = run {
        // Up to Android 7 a connect goes on after it has been let go of.
        val poller = poller(joinMs = 20)
        val answer = async { poller.poll("a") }
        val main = next(api + "a")
        next(bell + "a").reply.complete(nothing)
        answer.await()
        main.letGo.await()
        main.connect()
        val lost = async { poller.poll("a") }
        next(bell + "a").fails()
        next(api + "a").fails()
        lost.await()
        assertEquals("nothing stands", PairingLink.NoConnection, poller.link.value)
    }

    @Test
    fun bothIdsAreListenedToAtTheSameTimeAndAskedAgainAfterEveryAnswer() = run {
        val poller = poller()
        val got = Channel<String>(Channel.UNLIMITED)
        val listeners = listOf("uuid", "digits").map { id -> launch { poller.listen(id) { got.send("$id ${it.optString("type")}") } } }
        val first = listOf(calls.receive(), calls.receive()).associateBy { it.url }
        assertEquals(setOf(api + "uuid", api + "digits"), first.keys)
        first.getValue(api + "digits").reply.complete(name)
        assertEquals("digits user_info", got.receive())
        next(api + "digits").reply.complete(nothing)
        next(api + "digits").reply.complete(key)
        assertEquals("digits vpn_config_processed", got.receive())
        val open = next(api + "digits")
        listeners.forEach { it.cancelAndJoin() }
        open.letGo.await()
        first.getValue(api + "uuid").letGo.await()
        assertNull(got.tryReceive().getOrNull())
    }

    // ---- the mirrors of the signed list

    private val door = "https://door.example/"
    private val other = "https://other.example/"

    /** [known]: the mirror that worked within the day; [others]: every other one, [asked] counts the questions for them. */
    private inner class Doors(val known: List<String> = emptyList(), val others: List<String> = emptyList()) : PairingPoller.Doors {
        val asked = java.util.concurrent.atomic.AtomicInteger(0)
        val answered = java.util.concurrent.CopyOnWriteArrayList<String>()
        override suspend fun known(id: String) = known.map { it + id }
        override suspend fun others(id: String): List<String> { asked.incrementAndGet(); return others.map { it + id } }
        override fun answered(url: String) { answered += url }
    }

    private fun withDoors(doors: Doors, doorsMs: Long = 60_000) = PairingPoller(
        ask = { url, connected ->
            val call = Call(url, connected)
            calls.send(call)
            try {
                call.reply.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                call.letGo.complete(Unit)
                throw e
            }
        },
        addresses = { id -> listOf(api + id, bell + id) },
        working = working, doors = doors,
        joinAfterMs = 60_000, doorsAfterMs = doorsMs, steadyAfterMs = 1, silentAfterMs = 60_000, pauseMs = 1, longPauseMs = 60_000,
    )

    @Test
    fun aMirrorIsAskedWhenBothUsualAddressesFail() = run {
        val doors = Doors(others = listOf(door))
        val answer = async { withDoors(doors).poll("id") }
        next(api + "id").fails()
        next(bell + "id").fails()
        next(door + "id").reply.complete("{\"type\":\"user_info\"}")
        assertTrue(answer.await() is PairingPoller.Answer.Data)
        assertEquals(listOf(door + "id"), doors.answered)
        assertEquals("a mirror has no place among the usual two", 0, working.place)
    }

    @Test
    fun aSilentNetworkBringsTheMirrorsInToo() = run {
        val doors = Doors(others = listOf(door, other))
        val answer = async { withDoors(doors, doorsMs = 1).poll("id") }
        val silent = next(api + "id")
        val urls = setOf(calls.receive(), calls.receive()).onEach { if (it.url == other + "id") it.reply.complete("{\"type\":\"timeout\"}") }.map { it.url }.toSet()
        assertEquals(setOf(door + "id", other + "id"), urls)
        assertEquals(PairingPoller.Answer.Nothing, answer.await())
        silent.letGo.await()
        assertEquals(1, doors.asked.get())
    }

    @Test
    fun theMirrorThatWorkedIsAskedAlongWithTheFirst() = run {
        val doors = Doors(known = listOf(door), others = listOf(door, other))
        val answer = async { withDoors(doors).poll("id") }
        val both = listOf(calls.receive(), calls.receive())
        assertEquals(setOf(api + "id", door + "id"), both.map { it.url }.toSet())
        both.first { it.url == door + "id" }.reply.complete("{\"type\":\"timeout\"}")
        assertEquals(PairingPoller.Answer.Nothing, answer.await())
        assertEquals("no search for others while one answers", 0, doors.asked.get())
    }

    @Test
    fun noMirrorAnswersEither() = run {
        val doors = Doors(others = listOf(door))
        val poller = withDoors(doors)
        val answer = async { poller.poll("id") }
        next(api + "id").fails()
        next(bell + "id").fails()
        next(door + "id").fails()
        assertEquals(PairingPoller.Answer.Unreachable, answer.await())
        assertEquals(PairingLink.NoConnection, poller.link.value)
        assertEquals("once per question", 1, doors.asked.get())
    }

    @Test
    fun anEmptyListEndsTheQuestion() = run {
        val poller = withDoors(Doors())
        val answer = async { poller.poll("id") }
        next(api + "id").fails()
        next(bell + "id").fails()
        assertEquals(PairingPoller.Answer.Unreachable, answer.await())
        assertEquals(PairingLink.NoConnection, poller.link.value)
    }

    @Test
    fun ourServersOwnErrorBringsNoMirrors() = run {
        val doors = Doors(others = listOf(door))
        val answer = async { withDoors(doors).poll("id") }
        next(api + "id").apply { connect(); fails() }
        next(bell + "id").apply { connect(); fails() }
        assertEquals(PairingPoller.Answer.Unreachable, answer.await())
        assertEquals("the way is open, the server is at fault", 0, doors.asked.get())
    }

    @Test
    fun theRequestItselfConnectsOnlyWithTlsAndLetsGoWhenCancelled() = run {
        // A server that takes the connection and never says a word: what a network does that drops the handshake.
        ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val taken = CountDownLatch(1)
            val closed = CountDownLatch(1)
            Thread {
                runCatching {
                    server.accept().use { socket ->
                        taken.countDown()
                        val input = socket.getInputStream()
                        while (input.read() >= 0) { /* the client's hello */ }
                    }
                }
                closed.countDown()
            }.apply { isDaemon = true }.start()
            val connected = AtomicBoolean(false)
            val request = launch { PairingPoller.request("https://127.0.0.1:${server.localPort}/poll?uuid=x") { connected.set(true) } }
            while (!taken.await(20, TimeUnit.MILLISECONDS)) delay(20)
            delay(300)
            assertFalse("a TCP connection alone is no connection to our server", connected.get())
            request.cancelAndJoin()
            assertTrue("the connection is closed", closed.await(5, TimeUnit.SECONDS))
        }
    }

    private val webproxy = "tg://webproxy?server=proxy.example.com&secret=dd00000000000000000000000000000000"

    @Test
    fun theProxyForTelegramIsTheOneTheLastAnswerNames() = runBlocking {
        val poller = PairingPoller(
            ask = { url, connected -> Call(url, connected).also { calls.send(it) }.reply.await() },
            addresses = { id -> listOf("https://api.example/poll?uuid=$id&redeliver=1", "https://bell.example/x/poll?uuid=$id") },
            working = working, joinAfterMs = 60_000, steadyAfterMs = 1, silentAfterMs = 60_000, pauseMs = 1, longPauseMs = 1,
        )
        val asking = launch { poller.listen("1") { } }
        withTimeout(10_000) {
            assertNull(poller.proxy.value)
            calls.receive().reply.complete("""{"type":"timeout","tg":["$webproxy","tg://proxy?server=192.0.2.10&port=443&secret=dd00"]}""")
            val proxy = poller.proxy.first { it != null }!!
            assertEquals(webproxy, proxy.link)
            assertEquals("https://api.example/tg?c=1234567890", proxy.page("1234567890"))
            // What the bot sends says nothing of it.
            calls.receive().reply.complete(name)
            // The other address answers: its page.
            calls.receive().fails()
            calls.receive().also { assertTrue(it.url.startsWith("https://bell.example/x/poll")) }
                .reply.complete("""{"type":"timeout","tg":["$webproxy"]}""")
            poller.proxy.first { it?.page("1") == "https://bell.example/x/tg?c=1" }
            // The server names none any more.
            calls.receive().reply.complete(nothing)
            poller.proxy.first { it == null }
        }
        asking.cancelAndJoin()
    }

    @Test
    fun onlyAProxyForTelegramIsTakenFromTheServer() {
        fun link(tg: String) = TelegramProxy.of(org.json.JSONObject("""{"type":"timeout","tg":$tg}"""), "https://api/poll?uuid=1")?.link
        assertEquals(webproxy, link("""["$webproxy"]"""))
        assertEquals("tg://proxy?server=192.0.2.10", link("""["https://t.me/webproxy?server=a","tg://resolve?domain=x",7,null,"tg://proxy?server=192.0.2.10"]"""))
        for (none in listOf("[]", "\"$webproxy\"", "{}", "null", """["intent://x#Intent;end"]""", """["tg://webproxy"]""", """[" $webproxy"]""", """["tg://proxy?server=a b"]""")) {
            assertNull(none, link(none))
        }
    }
}
