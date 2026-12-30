package com.vpn4tv.app.converter

import com.vpn4tv.app.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Whether the pairing screen has our server, as far as its questions can tell. */
enum class PairingLink { Connecting, Connected, NoConnection }

/**
 * The pairing screen's question to the key server, "has the bot sent anything for this id?": a long poll that the
 * server holds for 25 s.
 *
 * Until 5.8.8 the two ids of the screen, the one in the QR and the ten digits, were asked one after the other, and
 * each of them at both addresses in turn. Where a network drops what goes to api.vpn4tv.com without a word, the
 * first question reached the server a minute after the screen had opened (30 s for each of api's two addresses) and
 * the first one for the digits after almost two and a half. By the server's count (2026-12-26…28) one key in five
 * was never picked up: the screen had been closed by then.
 *
 * Now both ids are asked at the same time, a [listen] for each, and the second address joins as soon as the first
 * has failed or has not CONNECTED within [joinAfterMs]. The first keeps its own limits meanwhile, so a network that
 * is slow and not closed loses nothing. An address that failed is asked again every [longPauseMs] for as long as the
 * other one is still trying: the mirror may answer with an error while our server restarts, and a silent api takes
 * a minute or two to give up. The address that answered is the first to be asked from then on.
 *
 * Where neither of the two lets anybody in, the mirrors of the signed list are asked as well ([Doors]).
 */
class PairingPoller(
    /**
     * One GET. Calls back when the connection stands (TLS included), returns the body of a good answer, throws for
     * anything else. Cancelled, it lets go of the connection at once.
     */
    private val ask: suspend (url: String, onConnected: () -> Unit) -> String,
    /** The addresses for an id, the main one first. */
    private val addresses: (id: String) -> List<String>,
    private val working: Working = lastWorking,
    private val doors: Doors = Doors.None,
    private val joinAfterMs: Long = 5_000,
    private val doorsAfterMs: Long = 10_000,
    private val steadyAfterMs: Long = 1_500,
    private val silentAfterMs: Long = 20_000,
    private val pauseMs: Long = 1_000,
    private val longPauseMs: Long = 5_000,
) {
    /** Which of the addresses answered last: its place in the list. */
    class Working { @Volatile var place = 0 }

    /** The mirrors of the signed list ([Mirrors]), asked beside the two addresses the app knows. */
    interface Doors {
        /** The address for an id at the mirror that let a request through within the day: asked along with the first. */
        suspend fun known(id: String): List<String>

        /** At every other mirror: once per question, when neither of the usual addresses has connected. */
        suspend fun others(id: String): List<String>

        /** The server answered at [url], a mirror's or not. */
        fun answered(url: String)

        object None : Doors {
            override suspend fun known(id: String) = emptyList<String>()
            override suspend fun others(id: String) = emptyList<String>()
            override fun answered(url: String) = Unit
        }
    }

    sealed interface Answer {
        /** What the bot sent. */
        data class Data(val json: JSONObject) : Answer
        /** The server was reached and has nothing yet. */
        object Nothing : Answer
        /** No address answered. */
        object Unreachable : Answer
    }

    /** What happens during one question. */
    private sealed interface Event {
        class End(val place: Int, val json: JSONObject?, val stood: Boolean) : Event
        /** The first address has had its time to connect: the others too. */
        object Join : Event
        class Again(val place: Int) : Event
        /** None of the usual addresses has connected in its time: the others of the list. */
        object Doors : Event
        /** More addresses to ask at, [others] when these were the last there are. */
        class More(val urls: List<String>, val others: Boolean) : Event
    }

    private val linkState = MutableStateFlow(PairingLink.Connecting)
    val link: StateFlow<PairingLink> = linkState.asStateFlow()

    private val proxyState = MutableStateFlow<TelegramProxy?>(null)

    /** Our proxy for Telegram, while the server names one. */
    val proxy: StateFlow<TelegramProxy?> = proxyState.asStateFlow()

    /** Connections that stand at this moment, of both ids. */
    private val standing = AtomicInteger(0)

    /** Asks for [id] until it is cancelled; [onData] gets everything the bot sends. */
    suspend fun listen(id: String, onData: suspend (JSONObject) -> Unit) {
        while (true) {
            val pause = when (val answer = poll(id)) {
                is Answer.Data -> {
                    onData(answer.json)
                    // The server gives a key again for three minutes; what else it sends is followed by the key.
                    if (answer.json.optString("type") == "vpn_config_processed") longPauseMs else pauseMs
                }
                Answer.Nothing -> pauseMs
                Answer.Unreachable -> longPauseMs
            }
            delay(pause)
        }
    }

    /** The questions start anew (the app is back on the screen): what was known of the connection is old. */
    fun startAnew() {
        linkState.value = PairingLink.Connecting
    }

    /** One question, at one address or at both; the first answer ends it. */
    suspend fun poll(id: String): Answer = coroutineScope {
        val urls = addresses(id).toMutableList()
        val usual = urls.size
        val order = urls.indices.sortedByDescending { it == working.place }
        val events = Channel<Event>(Channel.UNLIMITED)
        val connected = AtomicBoolean(false)
        /** Connections of this question that stand at this moment. */
        val here = AtomicInteger(0)
        val asked = HashSet<Int>()
        var open = 0
        var reached = false
        /** The other mirrors have been asked for; and whether their addresses are still to come. */
        var othersAsked = false
        var othersDue = false

        fun askAt(place: Int) {
            asked += place
            open++
            launch {
                val stands = Standing(this, here) { connected.set(true) }
                val json = try {
                    // A page of the network's own (a login, a notice of the provider) is no answer of ours.
                    JSONObject(ask(urls[place], stands::begin))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } finally {
                    stands.end()
                }
                events.send(Event.End(place, json, stands.begun))
            }
        }

        fun askOthers() {
            if (othersAsked) return
            othersAsked = true
            othersDue = true
            launch { events.send(Event.More(doors.others(id), others = true)) }
        }

        val silence = launch {
            delay(silentAfterMs)
            if (standing.get() == 0 && !reached) linkState.value = PairingLink.NoConnection
        }
        askAt(order.first())
        launch {
            delay(joinAfterMs)
            // Not even a connection yet: the other address too, the first goes on.
            if (!connected.get()) events.send(Event.Join)
        }
        launch { doors.known(id).takeIf { it.isNotEmpty() }?.let { events.send(Event.More(it, others = false)) } }
        launch {
            delay(doorsAfterMs)
            if (!connected.get()) events.send(Event.Doors)
        }
        var answer: Answer? = null
        while (answer == null) {
            when (val event = events.receive()) {
                Event.Join -> order.filter { it !in asked }.forEach { askAt(it) }
                Event.Doors -> askOthers()
                is Event.More -> {
                    if (event.others) othersDue = false
                    for (url in event.urls) {
                        if (url in urls) continue
                        urls += url
                        askAt(urls.lastIndex)
                    }
                    // Nothing new, and the usual ones have given up meanwhile. The other id may have its connection.
                    if (open == 0 && !othersDue) {
                        if (standing.get() == 0) linkState.value = PairingLink.NoConnection
                        answer = Answer.Unreachable
                    }
                }
                // Not while the other one holds the question.
                is Event.Again -> if (here.get() == 0) askAt(event.place)
                is Event.End -> {
                    open--
                    if (event.stood) reached = true
                    if (event.json != null) {
                        // A mirror has no place among the usual ones; [doors] remembers it.
                        if (event.place < usual) working.place = event.place
                        doors.answered(urls[event.place])
                        linkState.value = PairingLink.Connected
                        answer = if (event.json.optString("type") == "timeout") {
                            proxyState.value = TelegramProxy.of(event.json, urls[event.place])
                            Answer.Nothing
                        } else {
                            Answer.Data(event.json)
                        }
                    } else {
                        order.firstOrNull { it !in asked }?.let { askAt(it) }
                        // Every address has failed and none was even reached: the network is shut to them.
                        if (open == 0 && !reached) askOthers()
                        if (open == 0 && othersDue) {
                            // Their addresses are on the way.
                        } else if (open > 0) {
                            // The other one may be silent for minutes: this one again meanwhile.
                            launch {
                                delay(longPauseMs)
                                events.send(Event.Again(event.place))
                            }
                        } else {
                            // Reached and answered with an error: nothing the user could check, our server is at fault.
                            if (standing.get() == 0) {
                                linkState.value = if (reached) PairingLink.Connecting else PairingLink.NoConnection
                            }
                            answer = Answer.Unreachable
                        }
                    }
                }
            }
        }
        silence.cancel()
        coroutineContext.cancelChildren()
        answer
    }

    /**
     * One connection, counted while it stands. "Connected" is said once it has stood for [steadyAfterMs]: the server
     * holds a question, an error of its own comes at once. [begin] may come late, from a request that is not waited
     * for any more: then it counts for nothing.
     */
    private inner class Standing(private val scope: CoroutineScope, private val here: AtomicInteger, private val onBegin: () -> Unit) {
        private val state = AtomicInteger(NEW)
        @Volatile var begun = false
            private set

        fun begin() {
            if (!state.compareAndSet(NEW, STANDS)) return
            begun = true
            here.incrementAndGet()
            standing.incrementAndGet()
            onBegin()
            scope.launch {
                delay(steadyAfterMs)
                if (state.get() == STANDS) linkState.value = PairingLink.Connected
            }
        }

        fun end() {
            if (state.getAndSet(ENDED) == STANDS) {
                here.decrementAndGet()
                standing.decrementAndGet()
            }
            scope.coroutineContext.cancelChildren()
        }
    }

    companion object {
        /** For as long as the process lives: the next screen starts with the address that works here. */
        private val lastWorking = Working()

        /** Our server was last reached by the mirror and not by its main address. */
        val byMirror: Boolean get() = lastWorking.place > 0

        private const val TIMEOUT_MS = 30_000

        private val userAgent by lazy {
            listOfNotNull(System.getProperty("http.agent"), "VPN4TV-Native/${BuildConfig.VERSION_NAME}").joinToString(" ")
        }

        private const val NEW = 0
        private const val STANDS = 1
        private const val ENDED = 2

        /**
         * [ask] for the app: the blocking request on a thread of its own, let go of by closing the connection. 30 s
         * for each of a name's addresses to connect, and 30 s for the answer (the server holds it for 25).
         */
        suspend fun request(url: String, onConnected: () -> Unit): String = suspendCancellableCoroutine { waiting ->
            val connection = AtomicReference<HttpURLConnection?>(null)
            val threads = Dispatchers.IO.asExecutor()
            waiting.invokeOnCancellation {
                // Closing may touch the network: not on the thread that cancels.
                connection.get()?.let { threads.execute { runCatching { it.disconnect() } } }
            }
            threads.execute {
                val body = runCatching {
                    // The system's DNS may take its time here, or give way to our own chain. Past our own VPN while
                    // it is up: the screen turns it off when it opens, but not one that is still connecting, that
                    // does not end, or that Android brings back (always-on), and a key whose time is over leaves
                    // a tunnel with nothing behind it.
                    val conn = HwidService.connected(url, pastVpn = true) {
                        connection.set(it)
                        if (!waiting.isActive) throw java.io.IOException("not waited for any more")
                        it.connectTimeout = TIMEOUT_MS
                        it.readTimeout = TIMEOUT_MS
                        // The app's version behind what Android says of the device: the server reads the model there.
                        it.setRequestProperty("User-Agent", userAgent)
                    }
                    // Up to Android 7 closing does not end a connect: not asked any more after all, the server would
                    // give the key to a question nobody waits for.
                    if (!waiting.isActive) throw java.io.IOException("not waited for any more")
                    onConnected()
                    conn.inputStream.bufferedReader().use { it.readText() }
                }
                runCatching { connection.get()?.disconnect() }
                body.fold({ waiting.resume(it) }, { waiting.resumeWithException(it) })
            }
        }
    }
}
