package com.vpn4tv.app.converter

import android.content.Context
import android.util.Log
import com.vpn4tv.app.Application
import com.vpn4tv.app.utils.LogPrivacy
import com.vpn4tv.app.utils.SupportNotes
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64

/**
 * More doors to our key server, for networks where api.vpn4tv.com and bell.a4e.ar are both closed.
 *
 * Their addresses are not in the app: a signed list of them lies in three places that nobody can close without
 * closing much else (Firestore, jsDelivr, Google Storage), so a new door needs a line in the list and no release
 * (owner, 2026-12-28: «давай доделаем googlestorage, чтобы 3 источника было»). The list holds only the doors beside
 * the two the app knows by itself, which stay first. The format and the rules: docs/mirrors.md of the server.
 */
object Mirrors {
    private const val TAG = "Mirrors"

    private val PLACES = listOf(
        "https://firestore.googleapis.com/v1/projects/static-files-519114/databases/(default)/documents/m/list",
        // «fastly», not «cdn»: the latter may come from Cloudflare, where api.vpn4tv.com stands, and go with it.
        "https://fastly.jsdelivr.net/gh/VPN4TV/net-config@main/m.json",
        "https://storage.googleapis.com/static-files-519114/m.json",
    )

    /** The two keys a list may be signed with. The second one is for the day the first is lost or stolen. */
    private const val MAIN_KEY =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAETHzlY5G9NE59oHHHpB7wEtJxHRm/oppFbrUK5HFP6HzQWGbVgnpCWZKcfB6btyAyAB76XQbM+hA1G3kyIVOK4Q=="
    private const val RESERVE_KEY =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEhip2aphLY/a1z3hG4AeBPYqDXWiars2ZR9A0W1fCWDR/qzkbIha6Pr2FctTveC+f4TZI0cbuWduye4778JbnNA=="

    /**
     * The newest list on the day of the build, so that a fresh install in a closed network has it at once.
     * .scripts/mirror_list.py writes it before a release; MirrorsTest checks its signature.
     */
    internal const val BUILT_IN_D =
        "eyJzZXEiOjE3OTg0Njc3MDIsImhvc3RzIjpbeyJ1IjoiaHR0cHM6Ly9zdGF0aWMuYTRlLmFyIiwiaXAiOlsiMjEzLjEwOS4xNDcu" +
            "MzIiXX1dLCJsaXN0cyI6WyJodHRwczovL2ZpcmVzdG9yZS5nb29nbGVhcGlzLmNvbS92MS9wcm9qZWN0cy9zdGF0aWMtZmlsZXMt" +
            "NTE5MTE0L2RhdGFiYXNlcy8oZGVmYXVsdCkvZG9jdW1lbnRzL20vbGlzdCIsImh0dHBzOi8vZmFzdGx5LmpzZGVsaXZyLm5ldC9n" +
            "aC9WUE40VFYvbmV0LWNvbmZpZ0BtYWluL20uanNvbiIsImh0dHBzOi8vc3RvcmFnZS5nb29nbGVhcGlzLmNvbS9zdGF0aWMtZmls" +
            "ZXMtNTE5MTE0L20uanNvbiJdfQ"
    internal const val BUILT_IN_S =
        "MEQCIDCRRp2z1ttlOXFkJZgSbbHNcW8mV-LvN8yFD3cLNfrSAiAwJ_JnyAKxJvvlBJZyAWboxpkK1Jzdf3WUZ4yQXt_8Fg"

    /** One door: [base] stands in place of https://api.vpn4tv.com, [ips] are for a name that DNS does not find. */
    data class Mirror(val base: String, val ips: List<String>) {
        val host: String get() = runCatching { URI(base).host }.getOrNull().orEmpty().lowercase()
    }

    /** A list whose signature is good, [d] and [s] as they came. */
    data class Listing(
        val seq: Long, val hosts: List<Mirror>, val lists: List<String>, val byReserve: Boolean, val d: String, val s: String,
    )

    // ---------------------------------------------------------------- the list itself

    /** The file in whatever its place wraps it in: Firestore has it as a text inside a document, its quotes escaped. */
    private val ENVELOPE = Regex("""\{\\?"v\\?":1,\\?"d\\?":\\?"([\w-]+)\\?",\\?"s\\?":\\?"([\w-]+)\\?"\}""")

    internal fun find(answer: String): Listing? = ENVELOPE.find(answer)?.let { check(it.groupValues[1], it.groupValues[2]) }

    /** The list in [d] if [s] is a signature of either key over the text of [d] as it stands; null otherwise. */
    internal fun check(d: String, s: String, main: String = MAIN_KEY, reserve: String = RESERVE_KEY): Listing? {
        val byReserve = when {
            signed(d, s, main) -> false
            signed(d, s, reserve) -> true
            else -> return null
        }
        return try {
            read(JSONObject(String(decode(d), Charsets.UTF_8)), byReserve, d, s)
        } catch (e: Exception) {
            Log.w(TAG, "a signed list that is none: ${e.message}")
            null
        }
    }

    private fun signed(d: String, s: String, key: String): Boolean = try {
        val public = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(key)))
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(public)
            update(d.toByteArray(Charsets.US_ASCII))
            verify(decode(s))
        }
    } catch (e: Exception) {
        false
    }

    private fun decode(text: String): ByteArray = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(text)

    /** What is not understood is passed over, one by one: a later server may write more than this app knows. */
    private fun read(json: JSONObject, byReserve: Boolean, d: String, s: String): Listing? {
        val seq = json.optLong("seq", 0)
        if (seq <= 0) return null
        val hosts = ArrayList<Mirror>()
        json.optJSONArray("hosts")?.let { array ->
            for (i in 0 until minOf(array.length(), MAX_ITEMS)) {
                val item = array.optJSONObject(i) ?: continue
                val base = baseOf(item.opt("u") as? String) ?: continue
                val ips = item.optJSONArray("ip")?.let { a -> (0 until minOf(a.length(), MAX_ITEMS)).mapNotNull { a.opt(it) as? String } }
                hosts += Mirror(base, ips.orEmpty().filter { IPV4.matches(it) })
            }
        }
        val lists = json.optJSONArray("lists")?.let { a -> (0 until minOf(a.length(), MAX_ITEMS)).mapNotNull { addressOf(a.opt(it) as? String) } }
        return Listing(seq, hosts, lists.orEmpty(), byReserve, d, s)
    }

    private const val MAX_ITEMS = 50
    private val IPV4 = Regex("""(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)""")

    /** An https address that is one, or null. */
    private fun addressOf(text: String?): String? = try {
        val uri = URI(text.orEmpty())
        text?.takeIf { uri.scheme == "https" && !uri.host.isNullOrEmpty() && uri.userInfo == null && uri.fragment == null }
    } catch (_: Exception) {
        null
    }

    /** The beginning of a door's addresses: a name, a port and a path if there are any, no slash at the end. */
    private fun baseOf(text: String?): String? = addressOf(text)?.takeIf { URI(it).query == null }?.trimEnd('/')

    /**
     * The list to go by, of the one the app has and those it has just [received]. The newest wins; but a list signed
     * with the reserve key wins over any of the main one, and once the app has one it takes no other: a stolen main
     * key is taken back so, whatever number its thief writes.
     */
    internal fun choose(have: Listing?, received: List<Listing>): Listing? =
        (received + listOfNotNull(have)).let { all ->
            val reserve = all.filter { it.byReserve }
            // The one the app has comes last and wins only with a higher number: the same list again changes nothing.
            reserve.ifEmpty { all }.maxByOrNull { it.seq }
        }

    // ---------------------------------------------------------------- what the app has

    private const val PREFS = "mirrors"
    private const val KEY_D = "d"
    private const val KEY_S = "s"
    private const val KEY_DOOR = "door"
    private const val KEY_DOOR_AT = "door_at"
    private const val KEY_LIST_AT = "list_at"

    @Volatile
    private var current: Listing? = null

    private fun prefs() = Application.application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The best list so far: the one kept from the last time or the one the app came with. Off the main thread. */
    fun list(): Listing? = current ?: synchronized(this) {
        current ?: run {
            val kept = runCatching { prefs().let { p -> check(p.getString(KEY_D, null) ?: "", p.getString(KEY_S, null) ?: "") } }.getOrNull()
            choose(check(BUILT_IN_D, BUILT_IN_S), listOfNotNull(kept)).also { current = it }
        }
    }

    private fun keep(listing: Listing) {
        current = listing
        runCatching { prefs().edit().putString(KEY_D, listing.d).putString(KEY_S, listing.s).apply() }
    }

    /** Whether [host] is a door of ours, by the list. */
    fun knows(host: String?): Boolean = host != null && list()?.hosts?.any { it.host == host.lowercase() } == true

    /** The addresses the list gives for [host]. */
    fun ipsOf(host: String): List<String> = list()?.hosts?.firstOrNull { it.host == host.lowercase() }?.ips.orEmpty()

    // ---------------------------------------------------------------- the door that worked

    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** The mirror a request got through by within the last day: the next one starts there. Null: with the usual two. */
    fun lastDoor(): Mirror? = runCatching {
        val p = prefs()
        val base = p.getString(KEY_DOOR, null) ?: return@runCatching null
        if (System.currentTimeMillis() - p.getLong(KEY_DOOR_AT, 0) !in 0 until DAY_MS) return@runCatching null
        // Still in the list: a door taken out of it is not used any more.
        list()?.hosts?.firstOrNull { it.base == base }
    }.getOrNull()

    /** The server answered at [url]: remembered when it is a mirror's, and one of the usual two ends that. */
    fun worked(url: String) {
        runCatching {
            val door = list()?.hosts?.firstOrNull { url.startsWith(it.base + "/") }
            val p = prefs()
            when {
                door != null -> {
                    p.edit().putString(KEY_DOOR, door.base).putLong(KEY_DOOR_AT, System.currentTimeMillis()).apply()
                    SupportNotes.add("our server answered through ${door.host}")
                }
                p.contains(KEY_DOOR) -> p.edit().remove(KEY_DOOR).remove(KEY_DOOR_AT).apply()
            }
        }
    }

    /** [pathAndQuery] («/configs/…») at every door of the list, in its order; [except] is left out. */
    fun addresses(pathAndQuery: String, except: Mirror? = null): List<String> =
        list()?.hosts.orEmpty().filter { it.base != except?.base }.map { it.base + pathAndQuery }

    // ---------------------------------------------------------------- getting the list

    private const val AFTER_SUCCESS_MS = 10 * 60_000L
    private const val AFTER_FAILURE_MS = 30_000L
    private const val PLACE_TIMEOUT_MS = 8_000
    private const val OTHERS_WAIT_MS = 2_000L
    private const val MAX_BYTES = 64 * 1024

    private val turn = Any()
    private var nextAt = 0L
    private var failures = 0

    /** When the list may be asked for again: 10 minutes after a success; after a failure 30 s, twice as long each time, 10 minutes at most. */
    internal fun pauseMs(failures: Int): Long =
        if (failures == 0) AFTER_SUCCESS_MS else minOf(AFTER_FAILURE_MS shl minOf(failures - 1, 10), AFTER_SUCCESS_MS)

    /**
     * Asks every place for the list at once, by [via] (null: the app's usual way), and takes the best of what comes:
     * the first good one, and what the others bring within two seconds of it. Not more often than [pauseMs] says;
     * who comes too early goes by the list there is, who comes while another asks waits for that. Blocking, ten
     * seconds or so at most.
     */
    fun refresh(via: android.net.Network? = null) = synchronized(turn) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < nextAt) return@synchronized
        val have = list()
        val received = fetch((PLACES + have?.lists.orEmpty()).distinct(), via)
        failures = if (received.isEmpty()) failures + 1 else 0
        nextAt = android.os.SystemClock.elapsedRealtime() + pauseMs(failures)
        val chosen = choose(have, received)
        Log.i(TAG, "lists received: ${received.size}, seq ${received.map { it.seq }}, now ${chosen?.seq}")
        SupportNotes.add(if (received.isEmpty()) "mirrors: no list came" else "mirrors: a list came from ${received.size} places, ${chosen?.hosts?.size} doors")
        if (received.isNotEmpty()) runCatching { prefs().edit().putLong(KEY_LIST_AT, System.currentTimeMillis()).apply() }
        if (chosen != null && chosen != have) keep(chosen)
    }

    /** Once a week while everything works (UpdateProfileWork), so that the list is there on the day it is needed. */
    fun refreshWeekly() {
        val at = runCatching { prefs().getLong(KEY_LIST_AT, 0) }.getOrDefault(0)
        if (System.currentTimeMillis() - at !in 0 until 7 * DAY_MS) refresh()
    }

    private fun fetch(places: List<String>, via: android.net.Network?): List<Listing> {
        val pool = Executors.newFixedThreadPool(places.size) { task -> Thread(task, "mirror-list").apply { isDaemon = true } }
        val answers = ExecutorCompletionService<Listing?>(pool)
        places.forEach { place -> answers.submit { ask(place, via) } }
        val received = ArrayList<Listing>()
        var until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PLACE_TIMEOUT_MS + OTHERS_WAIT_MS)
        try {
            repeat(places.size) {
                val done = answers.poll(until - System.nanoTime(), TimeUnit.NANOSECONDS) ?: return received
                runCatching { done.get() }.getOrNull()?.let { listing ->
                    if (received.isEmpty()) until = minOf(until, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OTHERS_WAIT_MS))
                    received += listing
                }
            }
        } finally {
            pool.shutdownNow()
        }
        return received
    }

    private fun ask(place: String, via: android.net.Network?): Listing? {
        var connection: HttpURLConnection? = null
        return try {
            connection = HwidService.openPlace(place, via)
            connection.connectTimeout = PLACE_TIMEOUT_MS
            connection.readTimeout = PLACE_TIMEOUT_MS
            connection.useCaches = false
            if (connection.responseCode != 200) throw java.io.IOException("HTTP ${connection.responseCode}")
            val text = connection.inputStream.use { input ->
                val buffer = ByteArray(MAX_BYTES)
                var read = 0
                while (read < buffer.size) {
                    val n = input.read(buffer, read, buffer.size - read)
                    if (n <= 0) break
                    read += n
                }
                String(buffer, 0, read, Charsets.UTF_8)
            }
            find(text) ?: throw java.io.IOException("no signed list in the answer")
        } catch (e: Exception) {
            Log.w(TAG, "${URI(place).host}: ${LogPrivacy.error(e)}")
            null
        } finally {
            connection?.disconnect()
        }
    }
}
