package com.vpn4tv.app.converter

import android.content.Context
import android.os.Build
import android.util.Base64
import com.vpn4tv.app.BuildConfig
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Metadata extracted from the subscription HTTP response headers.
 *
 * Hiddify / sing-box have a de-facto standard where the subscription server
 * advertises profile name, update interval, support URL, and per-user quota
 * via response headers. We honour all of them; the body is still the raw
 * proxy list that [ProxyParser] consumes.
 */
data class SubscriptionResponse(
    val body: String,
    /** `profile-title` header, base64-decoded if it had the `base64:` prefix. */
    val title: String?,
    /** `profile-update-interval` header value in hours. */
    val updateIntervalHours: Int?,
    /** `profile-web-page-url` header — provider's dashboard / billing page. */
    val webPageUrl: String?,
    /** `support-url` header — contact for the provider's support. */
    val supportUrl: String?,
    /** `subscription-userinfo` header, pre-parsed into fields. */
    val userInfo: SubscriptionUserInfo?,
    /** `x-vpn4tv-ru-direct: 0` from our server: no "Russia direct" for this subscription. */
    val ruDirectOff: Boolean = false,
    /** `x-vpn4tv-ru-vpn` from our server: more names kept on the VPN under "Russia direct". */
    val ruVpnExtra: List<String> = emptyList(),
    /** `x-vpn4tv-gen` from our server: the generation this key was made for (bg/GenerationWatch). */
    val generation: Long? = null,
)

data class SubscriptionUserInfo(
    val upload: Long?,
    val download: Long?,
    val total: Long?,
    val expireEpochSec: Long?,
) {
    fun toJson(): String = org.json.JSONObject().apply {
        upload?.let { put("u", it) }
        download?.let { put("d", it) }
        total?.let { put("t", it) }
        expireEpochSec?.let { put("e", it) }
    }.toString()

    companion object {
        fun fromJson(s: String?): SubscriptionUserInfo? {
            if (s.isNullOrBlank()) return null
            return try {
                val j = org.json.JSONObject(s)
                SubscriptionUserInfo(
                    upload = if (j.has("u")) j.getLong("u") else null,
                    download = if (j.has("d")) j.getLong("d") else null,
                    total = if (j.has("t")) j.getLong("t") else null,
                    expireEpochSec = if (j.has("e")) j.getLong("e") else null,
                )
            } catch (_: Exception) { null }
        }
    }
}

object HwidService {
    private const val PREFS = "hwid"
    private const val KEY = "device_hwid"
    private var cached: String? = null

    fun getHwid(context: Context): String {
        cached?.let { return it }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var hwid = prefs.getString(KEY, null)
        if (hwid.isNullOrEmpty()) {
            hwid = UUID.randomUUID().toString().replace("-", "")
            prefs.edit().putString(KEY, hwid).apply()
        }
        cached = hwid
        return hwid
    }

    private const val MAX_ATTEMPTS = 10
    private const val TIMEOUT_MS = 30000

    /** api.vpn4tv.com, when bell mirrors it, gets two short tries: where it is
     *  blocked (TSPU drops the SYN or the TLS handshake) the full 10 × 30 s
     *  kept the home screen on "loading" for minutes before the mirror, which
     *  answers at once on the same networks (6 Nov 2026: 29 of 33 such launches
     *  never reached it within an hour). The mirror keeps the full budget. */
    private const val PRIMARY_ATTEMPTS = 2
    private const val PRIMARY_TIMEOUT_MS = 5000

    /** bell's first try, and a try at a mirror of the signed list ([Mirrors]): where all of ours is closed, the
     *  next door should not wait for half a minute behind each of them. bell's later tries keep the full time. */
    private const val DOOR_TIMEOUT_MS = 15000

    /** Ends a quick try at [PRIMARY_TIMEOUT_MS] whatever the connection is
     *  doing: connect/read timeouts count per address and per read, and the
     *  HTTP stack moves on to the next of api's addresses (two IPv4, two IPv6)
     *  after each, so a dropped handshake would cost a multiple of them. */
    private val quickDeadlines = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "subscription-deadline").apply { isDaemon = true }
    }

    data class RetryProgress(val attempt: Int, val maxAttempts: Int, val mirror: Boolean)

    /**
     * Download subscription content + honour the Hiddify metadata headers.
     * Retries each endpoint on SocketTimeoutException (up to [MAX_ATTEMPTS];
     * api.vpn4tv.com before its mirror [PRIMARY_ATTEMPTS] × [PRIMARY_TIMEOUT_MS])
     * and falls back to the bell.a4e.ar mirror if api.vpn4tv.com is
     * unreachable from the user's network (ISP blocks, TSPU interference).
     * `onProgress` fires on every attempt so the UI can show a counter.
     *
     * When neither of the two answers, a key of ours is asked for at the
     * mirrors of the signed list, once each, before bell's remaining tries;
     * one that worked within the last day comes before everything ([Mirrors]).
     *
     * While the VPN is up the download goes through it, as the app's other
     * traffic does; when that fails for any reason but the server's own answer,
     * each server is asked once past the VPN as well ([pastTheVpn]).
     */
    fun fetchSubscription(
        context: Context,
        url: String,
        onProgress: ((RetryProgress) -> Unit)? = null,
        /**
         * Ask each server past the VPN first, when there is a VPN to go past: the download the key
         * server itself called for (bg/GenerationWatch), most likely because the servers of the key
         * in use are gone, and the tunnel with them.
         */
        pastVpnFirst: Boolean = false,
        /** The mirror before the main address: it has just answered where the main one has not (PairingPoller). */
        mirrorFirst: Boolean = false,
        /** The key has no servers yet: of a key page the servers in its link will do ([throughPage]). */
        adding: Boolean = false,
    ): SubscriptionResponse {
        val page = KeyPage.read(url) ?: return fetchLink(context, url, onProgress, pastVpnFirst, mirrorFirst)
        return throughPage(page, adding) { fetchLink(context, it, onProgress, pastVpnFirst, mirrorFirst) }
    }

    /** What is fetched rather than read: a link to a subscription, a key page ([KeyPage]) in any of its forms included. */
    fun isAddress(line: String): Boolean =
        line.startsWith("http://") || line.startsWith("https://") || KeyPage.read(line) != null

    /**
     * The subscription of a key page with the page's own servers after its servers, both every time: the main server is
     * only in the page. While the key is being added the page's servers do without a subscription that gives nothing, a
     * later refresh brings the rest. At a refresh they do not: the servers of the subscription would go out of the key.
     */
    internal fun throughPage(
        page: KeyPage, adding: Boolean, download: (String) -> SubscriptionResponse,
    ): SubscriptionResponse {
        val alone = SubscriptionResponse(
            body = page.links.joinToString("\n"), title = page.name.takeIf { adding }, updateIntervalHours = null,
            webPageUrl = null, supportUrl = null, userInfo = null,
        )
        val link = page.subscription ?: return alone
        val aloneWillDo = adding && page.links.isNotEmpty()
        val answer = try {
            download(link)
        } catch (e: java.io.IOException) {
            if (!aloneWillDo) throw e
            com.vpn4tv.app.utils.SupportNotes.add("key page: its subscription did not answer, the servers of the page alone")
            return alone
        }
        val own = ProxyParser.parseSubscription(answer.body).size
        if (own == 0) return if (aloneWillDo) alone else answer
        val both = (listOf(ProxyParser.plainList(answer.body).trimEnd()) + page.links).joinToString("\n")
        // A subscription may be a whole config instead of a list: with links after it one of the two is lost. It stays as it is.
        val whole = !answer.body.trimStart().startsWith("{") &&
            ProxyParser.parseSubscription(both).size == own + ProxyParser.parseSubscription(alone.body).size
        return answer.copy(body = if (whole) both else answer.body, title = answer.title ?: page.name.takeIf { adding })
    }

    private fun fetchLink(
        context: Context, url: String, onProgress: ((RetryProgress) -> Unit)?, pastVpnFirst: Boolean, mirrorFirst: Boolean,
    ): SubscriptionResponse {
        val path = pathAtOurs(url)
        val door = if (path != null) Mirrors.lastDoor() else null
        // What a mirror's server refused with: said at the end, when nobody else has answered. Not at once, for a
        // mirror may be out of order itself.
        val refused = ArrayList<ServerAnswered>()
        if (door != null) {
            onProgress?.invoke(RetryProgress(1, 1, true))
            throughDoor(context, door.base + path, refused)?.let { return it }
        }
        val endpoints = endpointsWithMirror(url).let { if (mirrorFirst) it.reversed() else it }
        if (pastVpnFirst) {
            for ((index, endpoint) in endpoints.withIndex()) {
                val quick = index == 0 && endpoints.size > 1
                pastTheVpn(context, endpoint, if (quick) PRIMARY_TIMEOUT_MS else TIMEOUT_MS, quick)?.let { return it }
            }
        }
        // Through a VPN with a way past it, a name the tunnel's DNS does not find goes past it at once
        // ([pastTheVpn] has the DoH chain and our anchor too): the chain through the same tunnel took
        // a minute and a half to fail on a tunnel that carried nothing (emulator, 2026-12-02).
        val chainThrough = pastVpnNetwork() == null
        var lastError: Exception? = null
        // One of ours that was reached and refused: the way is open, other doors would hear the same.
        var answered = false
        var doorsTried = false
        for ((endpointIdx, endpoint) in endpoints.withIndex()) {
            val isMirror = endpoint != url
            val quick = endpointIdx == 0 && endpoints.size > 1
            val attempts = if (quick) PRIMARY_ATTEMPTS else MAX_ATTEMPTS
            for (attempt in 1..attempts) {
                val beforeDoors = path != null && endpointIdx == endpoints.lastIndex && attempt == 1
                val timeoutMs = if (quick) PRIMARY_TIMEOUT_MS else if (beforeDoors) DOOR_TIMEOUT_MS else TIMEOUT_MS
                onProgress?.invoke(RetryProgress(attempt, attempts, isMirror))
                try {
                    return fetchSubscriptionOnce(context, endpoint, timeoutMs, hardDeadline = quick, chain = chainThrough)
                        .also { if (path != null) Mirrors.worked(endpoint) }
                } catch (e: java.net.SocketTimeoutException) {
                    lastError = e
                    android.util.Log.w("HwidService", "fetchSubscription timeout ${attempt}/${attempts} @ ${com.vpn4tv.app.utils.LogPrivacy.link(endpoint)}")
                    com.vpn4tv.app.utils.SupportNotes.add("key: no answer from ${com.vpn4tv.app.utils.LogPrivacy.link(endpoint)} (try $attempt of $attempts)")
                    if (attempt == 1) pastTheVpn(context, endpoint, timeoutMs, quick)?.let { return it }
                    if (beforeDoors && !answered) {
                        doorsTried = true
                        throughOtherDoors(context, path!!, door, onProgress, refused)?.let { return it }
                    }
                    if (attempt < attempts) Thread.sleep(1000L)
                } catch (e: java.io.IOException) {
                    // Non-timeout IO (reset, 5xx) — jump to mirror without retries
                    lastError = e
                    android.util.Log.w("HwidService", "fetchSubscription IO error at ${com.vpn4tv.app.utils.LogPrivacy.link(endpoint)}: ${com.vpn4tv.app.utils.LogPrivacy.redactLinks(e.message)}")
                    // Which of the two servers said what: the line under the status on Home has the last one's words only.
                    com.vpn4tv.app.utils.SupportNotes.add(
                        "key: ${com.vpn4tv.app.utils.LogPrivacy.link(endpoint)} failed: ${e.javaClass.simpleName}: ${com.vpn4tv.app.utils.LogPrivacy.redactLinks(e.message)}",
                    )
                    // The server answered: the way to it is fine, another way would hear the same.
                    if (e is ServerAnswered) answered = true else pastTheVpn(context, endpoint, timeoutMs, quick)?.let { return it }
                    break
                }
            }
        }
        if (path != null && !answered && !doorsTried) throughOtherDoors(context, path, door, onProgress, refused)?.let { return it }
        if (!answered) refused.firstOrNull()?.let { throw it }
        throw lastError ?: java.net.SocketTimeoutException("all subscription endpoints exhausted")
    }

    /**
     * What of [url] stays the same at every door of our key server, «/configs/…», or null when the link is not to
     * our server by the names the app knows.
     */
    private fun pathAtOurs(url: String): String? =
        runCatching { URL(url) }.getOrNull()?.takeIf { it.protocol == "https" && it.host?.lowercase() in INFRA_HOSTS }?.file

    /** The mirrors of the signed list, [tried] apart, once each and in their order; the list is asked for anew first. */
    private fun throughOtherDoors(
        context: Context, path: String, tried: Mirrors.Mirror?, onProgress: ((RetryProgress) -> Unit)?,
        refused: MutableList<ServerAnswered>,
    ): SubscriptionResponse? {
        Mirrors.refresh(pastVpnNetwork())
        val doors = Mirrors.addresses(path, except = tried)
        for ((index, endpoint) in doors.withIndex()) {
            onProgress?.invoke(RetryProgress(index + 1, doors.size, true))
            throughDoor(context, endpoint, refused)?.let { return it }
        }
        return null
    }

    /**
     * One try at a mirror of the signed list: past the VPN while there is one to go past, for the usual two did not
     * answer through it either, then the app's usual way. Null when it did not work out; a refusal of the server
     * itself (a key that is no more) goes into [refused].
     */
    private fun throughDoor(context: Context, endpoint: String, refused: MutableList<ServerAnswered>): SubscriptionResponse? {
        val answer = pastTheVpn(context, endpoint, DOOR_TIMEOUT_MS, quick = false) ?: try {
            fetchSubscriptionOnce(context, endpoint, DOOR_TIMEOUT_MS, hardDeadline = false, chain = pastVpnNetwork() == null)
        } catch (e: java.io.IOException) {
            if (e is ServerAnswered && e.code in 400..499) refused += e
            com.vpn4tv.app.utils.SupportNotes.add(
                "key: ${com.vpn4tv.app.utils.LogPrivacy.link(endpoint)} failed: ${e.javaClass.simpleName}: ${com.vpn4tv.app.utils.LogPrivacy.redactLinks(e.message)}",
            )
            null
        }
        return answer?.also { Mirrors.worked(endpoint) }
    }

    /** The key server answered with an error status, [code]: the way to it works. */
    class ServerAnswered(message: String, val code: Int) : java.io.IOException(message)

    /**
     * One more try at [endpoint] past the VPN, by the network the core goes
     * out by, after the try through the VPN failed; null when the VPN is down
     * (nothing to go past), in proxy mode (the app goes direct anyway), or
     * when this try fails too.
     *
     * Why: report BSVV84 (2026-12-02, a Haier TV, a key of another service):
     * no server of the key answered, so nothing went through the tunnel, the
     * key's own download included, and the key could not get the provider's
     * new servers until the user turned the VPN off. The report already goes
     * this way (SupportReport); the VPN's own app may tie a socket to that
     * network as it may protect one. The download leaves as it does with the
     * VPN off, the way it went before the VPN was turned on.
     */
    private fun pastTheVpn(context: Context, endpoint: String, timeoutMs: Int, quick: Boolean): SubscriptionResponse? {
        if (!vpnToGoPast()) return null
        val link = com.vpn4tv.app.utils.LogPrivacy.link(endpoint)
        val network = com.vpn4tv.app.bg.DefaultNetworkMonitor.defaultNetwork
        if (network == null) {
            com.vpn4tv.app.utils.SupportNotes.add("key: $link past the VPN: the core was told no network")
            return null
        }
        return try {
            fetchSubscriptionOnce(context, endpoint, timeoutMs, hardDeadline = quick, via = network).also {
                com.vpn4tv.app.utils.SupportNotes.add("key: $link came past the VPN")
            }
        } catch (e: Exception) {
            com.vpn4tv.app.utils.SupportNotes.add(
                "key: $link past the VPN failed: ${e.javaClass.simpleName}: ${com.vpn4tv.app.utils.LogPrivacy.redactLinks(e.message)}",
            )
            null
        }
    }

    /** Our VPN is up in VPN mode: the app's own traffic goes through the tunnel, and there is a way past it. */
    private fun vpnToGoPast(): Boolean =
        (com.vpn4tv.app.bg.BoxService.globalStatus.value ?: com.vpn4tv.app.constant.Status.Stopped) != com.vpn4tv.app.constant.Status.Stopped &&
            !com.vpn4tv.app.bg.BoxService.proxyMode

    /** The network past the VPN, when there is a VPN to go past and the core was told one. */
    private fun pastVpnNetwork(): android.net.Network? =
        if (vpnToGoPast()) com.vpn4tv.app.bg.DefaultNetworkMonitor.defaultNetwork else null

    private fun fetchSubscriptionOnce(
        context: Context,
        url: String,
        timeoutMs: Int,
        hardDeadline: Boolean,
        via: android.net.Network? = null,
        chain: Boolean = true,
    ): SubscriptionResponse {
        // The connection may go to an address with the name in the Host header: ours by the link, not by conn.url.
        val notice = if (ownServer(url)) com.vpn4tv.app.utils.ExitReasons.pendingGuardNotice(context) else null
        val conn = open(url, via, chain) { prepare(context, it, timeoutMs, notice) }
        if (!hardDeadline) return readSubscription(context, conn, notice)
        val expired = java.util.concurrent.atomic.AtomicBoolean(false)
        val deadline = quickDeadlines.schedule(
            { expired.set(true); conn.disconnect() },
            timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS,
        )
        try {
            return readSubscription(context, conn, notice)
        } catch (e: java.io.IOException) {
            // disconnect() surfaces as "socket closed"/"canceled": still a timeout to the retry loop.
            if (expired.get() && e !is java.net.SocketTimeoutException) {
                throw java.net.SocketTimeoutException("no answer from ${com.vpn4tv.app.utils.LogPrivacy.link(url)} in $timeoutMs ms").apply { initCause(e) }
            }
            throw e
        } finally {
            deadline.cancel(false)
        }
    }

    /**
     * TCL's guard ended the VPN (utils/ExitReasons.pendingGuardNotice): our key server, and only ours, hears it once,
     * and its bot sends the customer the way out (owner 2026-11-18). Value "by=tguard-kill; at=<UTC time>".
     */
    internal const val VPN_ENDED_HEADER = "x-vpn4tv-vpn-ended"

    /** A link to our own key server or one of its mirrors, by the name in the link. */
    internal fun ownServer(url: String): Boolean {
        val host = runCatching { URL(url).host?.lowercase() }.getOrNull()
        return host in INFRA_HOSTS || Mirrors.knows(host)
    }

    /** What the key server is told, and the limits: before the connection is made. */
    private fun prepare(context: Context, conn: HttpURLConnection, timeoutMs: Int, notice: String?) {
        notice?.let { conn.setRequestProperty(VPN_ENDED_HEADER, it) }
        conn.setRequestProperty("x-hwid", getHwid(context))
        conn.setRequestProperty("x-device-os", "Android")
        conn.setRequestProperty("x-ver-os", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        // The app version decides what the backend may serve: naive needs a
        // client that sets route.default_domain_resolver (5.2.4+), xhttp needs
        // one that passes the transport's extra through (5.2.5+). Until now the
        // version went nowhere — the user agent was hardcoded to 0.1.0 and
        // x-ver-os carries the Android version — so the backend had to gate by
        // platform and a hand-maintained allowlist.
        conn.setRequestProperty("x-app-ver", BuildConfig.VERSION_NAME)
        conn.setRequestProperty("x-app-build", BuildConfig.VERSION_CODE.toString())
        conn.setRequestProperty("User-Agent", "VPN4TV-Native/${BuildConfig.VERSION_NAME}")
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
    }

    private fun readSubscription(context: Context, conn: HttpURLConnection, notice: String?): SubscriptionResponse {
        // Cap body at 2 MB — a real subscription is at most a few hundred
        // KB. Without this, a misconfigured server returning a huge
        // response (or an accidental redirect to a binary file) blows up
        // the heap with OutOfMemoryError inside ProxyParser.parseSubscription
        // (Vitals: 50103, 1 user).
        val maxBytes = 2 * 1024 * 1024
        // An error status before the body: HttpURLConnection's own exception
        // for it names the whole link, the key's token included, and that text
        // reaches the log and the error the user sees. Same IOException as before.
        val code = conn.responseCode
        if (code >= 400) throw ServerAnswered("HTTP $code from ${conn.url.host}", code)
        notice?.let { com.vpn4tv.app.utils.ExitReasons.guardNoticeDelivered(context, it) }
        val input = conn.inputStream
        val buf = ByteArray(maxBytes + 1)
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n <= 0) break
            read += n
        }
        if (read > maxBytes) {
            android.util.Log.w("HwidService", "Subscription response >${maxBytes / 1024 / 1024} MB, truncating (proxy links are usually in the first few KB)")
            read = maxBytes
        }
        val body = String(buf, 0, read, Charsets.UTF_8)
        return SubscriptionResponse(
            body = body,
            title = decodeTitleHeader(conn.getHeaderField("profile-title")),
            updateIntervalHours = conn.getHeaderField("profile-update-interval")?.toIntOrNull(),
            webPageUrl = conn.getHeaderField("profile-web-page-url"),
            supportUrl = conn.getHeaderField("support-url"),
            userInfo = parseUserInfo(conn.getHeaderField("subscription-userinfo")),
            ruDirectOff = conn.getHeaderField("x-vpn4tv-ru-direct")?.trim() == "0",
            ruVpnExtra = parseNameList(conn.getHeaderField("x-vpn4tv-ru-vpn")),
            generation = conn.getHeaderField("x-vpn4tv-gen")?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= 18 && it.all { c -> c in '0'..'9' } }?.toLong(),
        )
    }

    /**
     * Primary endpoint plus mirror for ISP-blocked users. bell.a4e.ar proxies
     * requests to api.vpn4tv.com; when the primary is unreachable (Russian
     * TSPU dropping TLS to api.vpn4tv.com, SocketTimeoutException cluster
     * on vc50313 AddProfile flow), the mirror delivers the same payload.
     */
    fun endpointsWithMirror(url: String): List<String> {
        val mirror = url.replace("//api.vpn4tv.com/", "//bell.a4e.ar/")
        return if (mirror != url) listOf(url, mirror) else listOf(url)
    }

    /**
     * The addresses to try for a request to our server, [url] at api.vpn4tv.com, in their order: the mirror that
     * worked within the day, the usual two, and then, only when somebody asks for more after all of these, every
     * other mirror of the signed list, asked for anew. [more] false ends them there: the server was reached, and
     * other doors would hear the same. Whoever got an answer says so to [Mirrors.worked].
     */
    fun waysTo(url: String, more: () -> Boolean = { true }): Sequence<String> = sequence {
        val path = pathAtOurs(url)
        val door = if (path != null) Mirrors.lastDoor() else null
        if (door != null) yield(door.base + path)
        yieldAll(endpointsWithMirror(url))
        if (path != null && more()) {
            Mirrors.refresh(pastVpnNetwork())
            yieldAll(Mirrors.addresses(path, except = door))
        }
    }

    /**
     * A request to [url], [set] up and ready to be read or written to. One to a mirror of the signed list is
     * connected already: by the mirror's name, and when that does not work out, by the addresses the list gives for
     * it, for a DNS that does not know the name or gives another address.
     */
    private fun open(
        url: String, via: android.net.Network?, chain: Boolean, set: (HttpURLConnection) -> Unit,
    ): HttpURLConnection {
        val host = URL(url).host
        if (!Mirrors.knows(host)) return openConnectionWithDnsFallback(url, via, chain).also(set)
        val ips = Mirrors.ipsOf(host)
        val byName = try {
            // Our own addresses for it are at hand: no need to go through the DoH servers.
            return openConnectionWithDnsFallback(url, via, chain && ips.isEmpty()).also { set(it); it.connect() }
        } catch (e: java.io.IOException) {
            e
        }
        val known = runCatching {
            (via?.getAllByName(host) ?: java.net.InetAddress.getAllByName(host)).map { it.hostAddress }
        }.getOrDefault(emptyList())
        for (ip in ips - known.filterNotNull().toSet()) {
            try {
                return byAddress(url, ip, host, via).also { set(it); it.connect() }
            } catch (e: java.io.IOException) {
                android.util.Log.w("HwidService", "$host by its address: ${com.vpn4tv.app.utils.LogPrivacy.redactLinks(e.message)}")
            }
        }
        throw byName
    }

    /** As [open], past our VPN while that is up, and connected whichever server it is ([PairingPoller], PlayKeys). */
    fun connected(url: String, pastVpn: Boolean, set: (HttpURLConnection) -> Unit): HttpURLConnection =
        open(url, if (pastVpn) pastVpnNetwork() else null, chain = true, set).also { it.connect() }

    /** The signed list asked for anew, past our VPN while that is up. Blocking. */
    fun refreshMirrors() = Mirrors.refresh(pastVpnNetwork())

    /** One of the places the signed list lies in ([Mirrors]). */
    internal fun openPlace(url: String, via: android.net.Network?): HttpURLConnection = openConnectionWithDnsFallback(url, via)

    /** Body-only shim so existing callers keep compiling during the transition. */
    fun downloadSubscription(context: Context, url: String): String =
        fetchSubscription(context, url).body

    /**
     * Open an HTTP connection with DNS fallback. If system DNS fails
     * (UnknownHostException — common when Russian ISPs block VPN-related
     * domains), resolve the hostname via the DoH chain and connect by IP
     * with the Host header set manually. For OUR OWN infra hosts there is a
     * final hardcoded anchor: if even the DoH chain is dead, connect to
     * bell's static IP with SNI/Host pinned to bell.a4e.ar.
     */
    fun openConnectionWithDnsFallbackPublic(url: String): HttpURLConnection =
        openConnectionWithDnsFallback(url)

    /** As [openConnectionWithDnsFallbackPublic], by the network under our VPN while that is up ([pastVpnNetwork]). */
    fun openConnectionPastOurVpn(url: String): HttpURLConnection =
        openConnectionWithDnsFallback(url, via = pastVpnNetwork())

    /** Last-resort anchor for OUR infrastructure. bell.a4e.ar mirrors
     *  api.vpn4tv.com path-for-path (see [endpointsWithMirror]), so both
     *  hosts can be served from bell's static IP with SNI bell.a4e.ar. */
    private const val INFRA_IP = "152.53.207.6"
    private const val INFRA_SNI = "bell.a4e.ar"
    private val INFRA_HOSTS = setOf("api.vpn4tv.com", "bell.a4e.ar")


    /**
     * TLS trust for our own hosts on old TVs. Android before 7.1 has no
     * ISRG Root X1 in its store, so every Let's Encrypt certificate — bell's
     * included, and bell is the last-resort mirror of api.vpn4tv.com — is
     * "Unacceptable certificate: CN=YR2, O=Let's Encrypt" there. Verification
     * stays: without it whoever intercepts DNS or the address hands the user
     * a subscription with their own servers. The two ISRG roots are simply
     * trusted alongside the system store. Fingerprints (SHA-256):
     *   X1 96:BC:EC:06:26:49:76:F3:74:60:77:9A:CF:28:C5:A7:CF:E8:A3:C0:AA:E1:1A:8F:FC:EE:05:C0:BD:DF:08:C6
     *   X2 69:72:9B:8E:15:A8:6E:FC:17:7A:57:AF:B7:17:1D:FC:64:AD:D2:8C:2F:CA:8C:F1:50:7E:34:45:3C:CB:14:70
     */
    object TrustedRoots {
        private const val ISRG_ROOT_X1 = """
-----BEGIN CERTIFICATE-----
MIIFazCCA1OgAwIBAgIRAIIQz7DSQONZRGPgu2OCiwAwDQYJKoZIhvcNAQELBQAw
TzELMAkGA1UEBhMCVVMxKTAnBgNVBAoTIEludGVybmV0IFNlY3VyaXR5IFJlc2Vh
cmNoIEdyb3VwMRUwEwYDVQQDEwxJU1JHIFJvb3QgWDEwHhcNMTUwNjA0MTEwNDM4
WhcNMzUwNjA0MTEwNDM4WjBPMQswCQYDVQQGEwJVUzEpMCcGA1UEChMgSW50ZXJu
ZXQgU2VjdXJpdHkgUmVzZWFyY2ggR3JvdXAxFTATBgNVBAMTDElTUkcgUm9vdCBY
MTCCAiIwDQYJKoZIhvcNAQEBBQADggIPADCCAgoCggIBAK3oJHP0FDfzm54rVygc
h77ct984kIxuPOZXoHj3dcKi/vVqbvYATyjb3miGbESTtrFj/RQSa78f0uoxmyF+
0TM8ukj13Xnfs7j/EvEhmkvBioZxaUpmZmyPfjxwv60pIgbz5MDmgK7iS4+3mX6U
A5/TR5d8mUgjU+g4rk8Kb4Mu0UlXjIB0ttov0DiNewNwIRt18jA8+o+u3dpjq+sW
T8KOEUt+zwvo/7V3LvSye0rgTBIlDHCNAymg4VMk7BPZ7hm/ELNKjD+Jo2FR3qyH
B5T0Y3HsLuJvW5iB4YlcNHlsdu87kGJ55tukmi8mxdAQ4Q7e2RCOFvu396j3x+UC
B5iPNgiV5+I3lg02dZ77DnKxHZu8A/lJBdiB3QW0KtZB6awBdpUKD9jf1b0SHzUv
KBds0pjBqAlkd25HN7rOrFleaJ1/ctaJxQZBKT5ZPt0m9STJEadao0xAH0ahmbWn
OlFuhjuefXKnEgV4We0+UXgVCwOPjdAvBbI+e0ocS3MFEvzG6uBQE3xDk3SzynTn
jh8BCNAw1FtxNrQHusEwMFxIt4I7mKZ9YIqioymCzLq9gwQbooMDQaHWBfEbwrbw
qHyGO0aoSCqI3Haadr8faqU9GY/rOPNk3sgrDQoo//fb4hVC1CLQJ13hef4Y53CI
rU7m2Ys6xt0nUW7/vGT1M0NPAgMBAAGjQjBAMA4GA1UdDwEB/wQEAwIBBjAPBgNV
HRMBAf8EBTADAQH/MB0GA1UdDgQWBBR5tFnme7bl5AFzgAiIyBpY9umbbjANBgkq
hkiG9w0BAQsFAAOCAgEAVR9YqbyyqFDQDLHYGmkgJykIrGF1XIpu+ILlaS/V9lZL
ubhzEFnTIZd+50xx+7LSYK05qAvqFyFWhfFQDlnrzuBZ6brJFe+GnY+EgPbk6ZGQ
3BebYhtF8GaV0nxvwuo77x/Py9auJ/GpsMiu/X1+mvoiBOv/2X/qkSsisRcOj/KK
NFtY2PwByVS5uCbMiogziUwthDyC3+6WVwW6LLv3xLfHTjuCvjHIInNzktHCgKQ5
ORAzI4JMPJ+GslWYHb4phowim57iaztXOoJwTdwJx4nLCgdNbOhdjsnvzqvHu7Ur
TkXWStAmzOVyyghqpZXjFaH3pO3JLF+l+/+sKAIuvtd7u+Nxe5AW0wdeRlN8NwdC
jNPElpzVmbUq4JUagEiuTDkHzsxHpFKVK7q4+63SM1N95R1NbdWhscdCb+ZAJzVc
oyi3B43njTOQ5yOf+1CceWxG1bQVs5ZufpsMljq4Ui0/1lvh+wjChP4kqKOJ2qxq
4RgqsahDYVvTH9w7jXbyLeiNdd8XM2w9U/t7y0Ff/9yi0GE44Za4rF2LN9d11TPA
mRGunUHBcnWEvgJBQl9nJEiU0Zsnvgc/ubhPgXRR4Xq37Z0j4r7g1SgEEzwxA57d
emyPxgcYxn/eR44/KJ4EBs+lVDR3veyJm+kXQ99b21/+jh5Xos1AnX5iItreGCc=
-----END CERTIFICATE-----
"""
        private const val ISRG_ROOT_X2 = """
-----BEGIN CERTIFICATE-----
MIICGzCCAaGgAwIBAgIQQdKd0XLq7qeAwSxs6S+HUjAKBggqhkjOPQQDAzBPMQsw
CQYDVQQGEwJVUzEpMCcGA1UEChMgSW50ZXJuZXQgU2VjdXJpdHkgUmVzZWFyY2gg
R3JvdXAxFTATBgNVBAMTDElTUkcgUm9vdCBYMjAeFw0yMDA5MDQwMDAwMDBaFw00
MDA5MTcxNjAwMDBaME8xCzAJBgNVBAYTAlVTMSkwJwYDVQQKEyBJbnRlcm5ldCBT
ZWN1cml0eSBSZXNlYXJjaCBHcm91cDEVMBMGA1UEAxMMSVNSRyBSb290IFgyMHYw
EAYHKoZIzj0CAQYFK4EEACIDYgAEzZvVn4CDCuwJSvMWSj5cz3es3mcFDR0HttwW
+1qLFNvicWDEukWVEYmO6gbf9yoWHKS5xcUy4APgHoIYOIvXRdgKam7mAHf7AlF9
ItgKbppbd9/w+kHsOdx1ymgHDB/qo0IwQDAOBgNVHQ8BAf8EBAMCAQYwDwYDVR0T
AQH/BAUwAwEB/zAdBgNVHQ4EFgQUfEKWrt5LSDv6kviejM9ti6lyN5UwCgYIKoZI
zj0EAwMDaAAwZQIwe3lORlCEwkSHRhtFcP9Ymd70/aTSVaYgLXTWNLxBo1BfASdW
tL4ndQavEi51mI38AjEAi/V3bNTIZargCyzuFJ0nN6T5U6VR5CmD1/iQMVtCnwr1
/q4AaOeMSQ+2b1tbFfLn
-----END CERTIFICATE-----
"""

        /*
         * Google's own roots, for two of the places the signed list of mirrors lies in (Mirrors). An old device trusts
         * them only through GlobalSign's signature over them, and that ends on 2028-01-28.
         */
        private const val GTS_ROOT_R1 = """
-----BEGIN CERTIFICATE-----
MIIFVzCCAz+gAwIBAgINAgPlk28xsBNJiGuiFzANBgkqhkiG9w0BAQwFADBHMQsw
CQYDVQQGEwJVUzEiMCAGA1UEChMZR29vZ2xlIFRydXN0IFNlcnZpY2VzIExMQzEU
MBIGA1UEAxMLR1RTIFJvb3QgUjEwHhcNMTYwNjIyMDAwMDAwWhcNMzYwNjIyMDAw
MDAwWjBHMQswCQYDVQQGEwJVUzEiMCAGA1UEChMZR29vZ2xlIFRydXN0IFNlcnZp
Y2VzIExMQzEUMBIGA1UEAxMLR1RTIFJvb3QgUjEwggIiMA0GCSqGSIb3DQEBAQUA
A4ICDwAwggIKAoICAQC2EQKLHuOhd5s73L+UPreVp0A8of2C+X0yBoJx9vaMf/vo
27xqLpeXo4xL+Sv2sfnOhB2x+cWX3u+58qPpvBKJXqeqUqv4IyfLpLGcY9vXmX7w
Cl7raKb0xlpHDU0QM+NOsROjyBhsS+z8CZDfnWQpJSMHobTSPS5g4M/SCYe7zUjw
TcLCeoiKu7rPWRnWr4+wB7CeMfGCwcDfLqZtbBkOtdh+JhpFAz2weaSUKK0Pfybl
qAj+lug8aJRT7oM6iCsVlgmy4HqMLnXWnOunVmSPlk9orj2XwoSPwLxAwAtcvfaH
szVsrBhQf4TgTM2S0yDpM7xSma8ytSmzJSq0SPly4cpk9+aCEI3oncKKiPo4Zor8
Y/kB+Xj9e1x3+naH+uzfsQ55lVe0vSbv1gHR6xYKu44LtcXFilWr06zqkUspzBmk
MiVOKvFlRNACzqrOSbTqn3yDsEB750Orp2yjj32JgfpMpf/VjsPOS+C12LOORc92
wO1AK/1TD7Cn1TsNsYqiA94xrcx36m97PtbfkSIS5r762DL8EGMUUXLeXdYWk70p
aDPvOmbsB4om3xPXV2V4J95eSRQAogB/mqghtqmxlbCluQ0WEdrHbEg8QOB+DVrN
VjzRlwW5y0vtOUucxD/SVRNuJLDWcfr0wbrM7Rv1/oFB2ACYPTrIrnqYNxgFlQID
AQABo0IwQDAOBgNVHQ8BAf8EBAMCAYYwDwYDVR0TAQH/BAUwAwEB/zAdBgNVHQ4E
FgQU5K8rJnEaK0gnhS9SZizv8IkTcT4wDQYJKoZIhvcNAQEMBQADggIBAJ+qQibb
C5u+/x6Wki4+omVKapi6Ist9wTrYggoGxval3sBOh2Z5ofmmWJyq+bXmYOfg6LEe
QkEzCzc9zolwFcq1JKjPa7XSQCGYzyI0zzvFIoTgxQ6KfF2I5DUkzps+GlQebtuy
h6f88/qBVRRiClmpIgUxPoLW7ttXNLwzldMXG+gnoot7TiYaelpkttGsN/H9oPM4
7HLwEXWdyzRSjeZ2axfG34arJ45JK3VmgRAhpuo+9K4l/3wV3s6MJT/KYnAK9y8J
ZgfIPxz88NtFMN9iiMG1D53Dn0reWVlHxYciNuaCp+0KueIHoI17eko8cdLiA6Ef
MgfdG+RCzgwARWGAtQsgWSl4vflVy2PFPEz0tv/bal8xa5meLMFrUKTX5hgUvYU/
Z6tGn6D/Qqc6f1zLXbBwHSs09dR2CQzreExZBfMzQsNhFRAbd03OIozUhfJFfbdT
6u9AWpQKXCBfTkBdYiJ23//OYb2MI3jSNwLgjt7RETeJ9r/tSQdirpLsQBqvFAnZ
0E6yove+7u7Y/9waLd64NnHi/Hm3lCXRSHNboTXns5lndcEZOitHTtNCjv0xyBZm
2tIMPNuzjsmhDYAPexZ3FL//2wmUspO8IFgV6dtxQ/PeEMMA3KgqlbbC1j+Qa3bb
bP6MvPJwNQzcmRk13NfIRmPVNnGuV/u3gm3c
-----END CERTIFICATE-----
"""
        private const val GTS_ROOT_R4 = """
-----BEGIN CERTIFICATE-----
MIICCTCCAY6gAwIBAgINAgPlwGjvYxqccpBQUjAKBggqhkjOPQQDAzBHMQswCQYD
VQQGEwJVUzEiMCAGA1UEChMZR29vZ2xlIFRydXN0IFNlcnZpY2VzIExMQzEUMBIG
A1UEAxMLR1RTIFJvb3QgUjQwHhcNMTYwNjIyMDAwMDAwWhcNMzYwNjIyMDAwMDAw
WjBHMQswCQYDVQQGEwJVUzEiMCAGA1UEChMZR29vZ2xlIFRydXN0IFNlcnZpY2Vz
IExMQzEUMBIGA1UEAxMLR1RTIFJvb3QgUjQwdjAQBgcqhkjOPQIBBgUrgQQAIgNi
AATzdHOnaItgrkO4NcWBMHtLSZ37wWHO5t5GvWvVYRg1rkDdc/eJkTBa6zzuhXyi
QHY7qca4R9gq55KRanPpsXI5nymfopjTX15YhmUPoYRlBtHci8nHc8iMai/lxKvR
HYqjQjBAMA4GA1UdDwEB/wQEAwIBhjAPBgNVHRMBAf8EBTADAQH/MB0GA1UdDgQW
BBSATNbrdP9JNqPV2Py1PsVq8JQdjDAKBggqhkjOPQQDAwNpADBmAjEA6ED/g94D
9J+uHXqnLrmvT/aDHQ4thQEd0dlq7A/Cr8deVl5c1RxYIigL9zC2L7F8AjEA8GE8
p/SgguMh1YQdc4acLa/KNJvxn7kjNuK8YAOdgLOaVsjh4rsUecrNIdSUtUlD
-----END CERTIFICATE-----
"""

        private fun systemTrustManager(): javax.net.ssl.X509TrustManager {
            val factory = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as java.security.KeyStore?)
            return factory.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
        }

        private fun bundledTrustManager(): javax.net.ssl.X509TrustManager {
            val certificates = java.security.cert.CertificateFactory.getInstance("X.509")
            val store = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType())
            store.load(null, null)
            listOf(ISRG_ROOT_X1, ISRG_ROOT_X2, GTS_ROOT_R1, GTS_ROOT_R4).forEachIndexed { index, pem ->
                store.setCertificateEntry("root-$index", certificates.generateCertificate(pem.trim().byteInputStream()))
            }
            val factory = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
            factory.init(store)
            return factory.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
        }

        /** System store first; the bundled roots only when the system says no. */
        val trustManager: javax.net.ssl.X509TrustManager by lazy {
            val system = systemTrustManager()
            val bundled = bundledTrustManager()
            object : javax.net.ssl.X509TrustManager {
                override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) =
                    system.checkClientTrusted(chain, authType)
                override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {
                    try {
                        system.checkServerTrusted(chain, authType)
                    } catch (systemRefused: java.security.cert.CertificateException) {
                        try {
                            bundled.checkServerTrusted(chain, authType)
                        } catch (_: java.security.cert.CertificateException) {
                            throw systemRefused
                        }
                    }
                }
                override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> =
                    system.acceptedIssuers + bundled.acceptedIssuers
            }
        }

        /**
         * The system store plus the bundled roots, or the system factory alone if building that fails.
         * Cheap TV boxes ship odd security providers: any throw here (KeyStoreException, a provider
         * RuntimeException) used to escape the API call that touched it first — the pairing screen on a
         * fresh install — and take the whole app down at launch. Without the extra roots only the
         * old-Android Let's Encrypt fallback is lost; the system store keeps working.
         */
        val socketFactory: javax.net.ssl.SSLSocketFactory by lazy {
            // Android 7.1 (API 25) and newer carry ISRG Root X1 themselves: the system factory as is,
            // exactly the path 5.2.6 took. The wrapper's own trust manager is suspected of the white
            // screen at launch on some TVs since 5.3.0 (the first API call waits on the whole system
            // store there, which takes minutes on some of them), so it is kept to the old devices
            // that need the bundled roots.
            if (android.os.Build.VERSION.SDK_INT >= 25) {
                return@lazy javax.net.ssl.HttpsURLConnection.getDefaultSSLSocketFactory()
            }
            try {
                val context = javax.net.ssl.SSLContext.getInstance("TLS")
                context.init(null, arrayOf(trustManager), null)
                context.socketFactory
            } catch (t: Throwable) {
                android.util.Log.w("HwidService", "bundled roots unavailable, system store only", t)
                javax.net.ssl.HttpsURLConnection.getDefaultSSLSocketFactory()
            }
        }

        fun apply(connection: HttpURLConnection): HttpURLConnection {
            if (connection is javax.net.ssl.HttpsURLConnection) {
                connection.sslSocketFactory = socketFactory
            }
            return connection
        }
    }

    /** [via]: the network to go by, past the VPN; null: the app's usual way. */
    private fun open(url: URL, via: android.net.Network?): java.net.URLConnection =
        via?.openConnection(url) ?: url.openConnection()

    /** [chain]: false to give up at once when the system's DNS does not find the name (no DoH chain, no anchor). */
    private fun openConnectionWithDnsFallback(url: String, via: android.net.Network? = null, chain: Boolean = true): HttpURLConnection {
        val host = URL(url).host
        return try {
            // Force resolution NOW: openConnection() alone never resolves, so
            // without this the UnknownHostException surfaced later at
            // getInputStream() in the caller — and this whole fallback path
            // never actually ran (the 2026-07 "subscription won't refresh"
            // incident shipped over exactly that dead code).
            if (via != null) via.getByName(host) else java.net.InetAddress.getByName(host)
            TrustedRoots.apply(open(URL(url), via) as HttpURLConnection)
        } catch (e: java.net.UnknownHostException) {
            if (!chain) throw e
            android.util.Log.w("HwidService", "System DNS failed for $host, trying DoH chain")
            val ip = resolveAllViaDoH(host, via).firstOrNull()
            when {
                ip != null -> {
                    android.util.Log.i("HwidService", "DoH resolved $host → $ip, connecting directly")
                    byAddress(url, ip, host, via)
                }
                host in INFRA_HOSTS -> {
                    // Total DNS blackout (system + whole DoH chain). Our infra
                    // has a stable address — pin it, with proper SNI so nginx
                    // picks the right vhost/cert.
                    android.util.Log.w("HwidService", "DoH chain dead too — pinning $host → $INFRA_IP (sni=$INFRA_SNI)")
                    byAddress("https://$INFRA_SNI${URL(url).file}", INFRA_IP, INFRA_SNI, via)
                }
                // A mirror of the signed list: its addresses are in the list.
                else -> Mirrors.ipsOf(host).firstOrNull()?.let { byAddress(url, it, host, via) }
                    ?: throw java.net.UnknownHostException("DoH fallback also failed for $host")
            }
        }
    }

    /**
     * [url] at the address [ip], past DNS: [name] in TLS and in the Host header, and the certificate checked against
     * it. Until 5.8.9 no name went to the server ([NamedTls]), and one found through DoH was believed with any valid
     * certificate at all.
     */
    private fun byAddress(url: String, ip: String, name: String, via: android.net.Network?): HttpURLConnection {
        val from = URL(url)
        val port = if (from.port == -1) "" else ":${from.port}"
        val conn = TrustedRoots.apply(open(URL("${from.protocol}://$ip$port${from.file}"), via) as HttpURLConnection)
        conn.setRequestProperty("Host", name + port)
        if (conn is javax.net.ssl.HttpsURLConnection) {
            conn.sslSocketFactory = NamedTls(name, TrustedRoots.socketFactory)
            conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, session ->
                javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier().verify(name, session)
            }
        }
        return conn
    }

    /** In-app DoH resolution chain. The endpoint list lives in
     *  [com.vpn4tv.app.utils.DnsProviders] — the single registry shared with
     *  DnsProber — so a provider added/reordered there propagates everywhere.
     *  2026-07: RKN killed Google AND Cloudflare DoH the same day; Quad9
     *  survived. Quad9 has no JSON API on :443, hence wireformat (RFC 8484)
     *  support: `wire = true` entries query with ?dns=<base64url> and parse
     *  the binary answer, which every DoH server speaks. Yandex is excluded
     *  by the registry's lastResort flag — resolving circumvention domains
     *  through a RU-jurisdiction resolver leaks exactly the wrong queries. */

    /**
     * What one DoH endpoint said about a name: [ips] (A records), and in
     * [outcome] a few words for support: "2 addresses", "no such name",
     * "no address", "server failure", "refused", "no answer (…)".
     */
    data class DohAnswer(val server: String, val ips: List<String>, val outcome: String) {
        override fun toString() = "$server $outcome"
    }

    /** All A records from the first DoH endpoint in the chain that answers. [via]: as in [openConnectionWithDnsFallback]. */
    fun resolveAllViaDoH(hostname: String, via: android.net.Network? = null): List<String> =
        askDoHChain(hostname, via).firstOrNull { it.ips.isNotEmpty() }?.ips.orEmpty()

    /** The chain's answers in its order, up to the first with addresses. */
    fun askDoHChain(
        hostname: String,
        via: android.net.Network? = null,
        endpoints: List<com.vpn4tv.app.utils.DnsProviders.Endpoint> = com.vpn4tv.app.utils.DnsProviders.resolutionEndpoints,
        timeoutMs: Int = 5000,
    ): List<DohAnswer> {
        val answers = ArrayList<DohAnswer>()
        for (ep in endpoints) {
            val answer = askDoH(ep, hostname, via, timeoutMs)
            answers.add(answer)
            if (answer.ips.isNotEmpty()) break
        }
        return answers
    }

    /** One DoH endpoint's answer for [hostname]'s A record; never throws. */
    fun askDoH(
        ep: com.vpn4tv.app.utils.DnsProviders.Endpoint,
        hostname: String,
        via: android.net.Network? = null,
        timeoutMs: Int = 5000,
    ): DohAnswer {
        val server = ep.url.removePrefix("https://").substringBefore('/')
        return try {
            val (rcode, ips) = if (ep.wire) askDoHWire(ep.url, hostname, via, timeoutMs) else askDoHJson(ep.url, hostname, via, timeoutMs)
            DohAnswer(server, ips, outcomeOf(rcode, ips.size))
        } catch (e: DohStatus) {
            // Quad9 answers 505 to every HTTP/1.1 request, and HttpURLConnection speaks nothing newer (2026-12-02).
            DohAnswer(server, emptyList(), "HTTP ${e.code}")
        } catch (e: Exception) {
            android.util.Log.w("HwidService", "DoH(${if (ep.wire) "wire" else "json"}) ${ep.url} failed for $hostname: ${e.message}")
            DohAnswer(server, emptyList(), "no answer (${e.javaClass.simpleName})")
        }
    }

    /** The chain's answers for support, servers with the same answer together: "9.9.9.9, 1.1.1.1: no such name; 8.8.8.8: 2 addresses". */
    fun chainWords(answers: List<DohAnswer>): String =
        answers.groupBy { it.outcome }.entries.joinToString("; ") { (outcome, same) ->
            same.map { it.server }.distinct().joinToString(", ") + ": " + outcome
        }

    /** A DoH server answered with an error status instead of a DNS message. */
    private class DohStatus(val code: Int) : java.io.IOException("HTTP $code")

    /** A DNS answer's words: [rcode] and how many addresses it had. */
    internal fun outcomeOf(rcode: Int, addresses: Int): String = when (rcode) {
        0 -> if (addresses == 0) "no address" else if (addresses == 1) "1 address" else "$addresses addresses"
        2 -> "server failure"
        3 -> "no such name"
        5 -> "refused"
        else -> "answer code $rcode"
    }

    private fun askDoHJson(dohUrl: String, hostname: String, via: android.net.Network?, timeoutMs: Int): Pair<Int, List<String>> {
        val queryUrl = "$dohUrl?name=${java.net.IDN.toASCII(hostname)}&type=A"
        val conn = open(URL(queryUrl), via) as HttpURLConnection
        conn.setRequestProperty("Accept", "application/dns-json")
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        val body = try {
            conn.responseCode.let { if (it != 200) throw DohStatus(it) }
            conn.inputStream.bufferedReader().readText()
        } finally {
            conn.disconnect()
        }
        // Parse DNS-over-HTTPS JSON response (Google JSON API shape)
        val json = org.json.JSONObject(body)
        val ips = mutableListOf<String>()
        val answers = json.optJSONArray("Answer")
        if (answers != null) {
            for (i in 0 until answers.length()) {
                val answer = answers.getJSONObject(i)
                if (answer.optInt("type") == 1) { // A record
                    val ip = answer.optString("data")
                    if (ip.isNotBlank()) ips.add(ip)
                }
            }
        }
        return json.optInt("Status", 0) to ips
    }

    /** RFC 8484 wireformat query: GET ?dns=<base64url(query)>. */
    private fun askDoHWire(dohUrl: String, hostname: String, via: android.net.Network?, timeoutMs: Int): Pair<Int, List<String>> {
        val q = Base64.encodeToString(
            buildDnsQuery(hostname),
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
        )
        val conn = open(URL("$dohUrl?dns=$q"), via) as HttpURLConnection
        conn.setRequestProperty("Accept", "application/dns-message")
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        val body = try {
            conn.responseCode.let { if (it != 200) throw DohStatus(it) }
            conn.inputStream.readBytes()
        } finally {
            conn.disconnect()
        }
        if (body.size < 12) throw java.io.IOException("short answer (${body.size} bytes)")
        return dnsRcode(body) to parseDnsAnswers(body)
    }

    /** The answer code of a DNS message (0 no error, 2 server failure, 3 no such name, 5 refused). */
    internal fun dnsRcode(msg: ByteArray): Int = msg[3].toInt() and 0x0F

    /** Minimal DNS query packet: one A question, RD set. */
    internal fun buildDnsQuery(hostname: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val id = (Math.random() * 0xFFFF).toInt()
        out.write(id shr 8); out.write(id and 0xFF)
        out.write(0x01); out.write(0x00)   // flags: RD
        out.write(0x00); out.write(0x01)   // QDCOUNT = 1
        repeat(6) { out.write(0x00) }      // ANCOUNT/NSCOUNT/ARCOUNT = 0
        // A name in another script goes as its ASCII form (xn--…), as any resolver expects it.
        for (label in java.net.IDN.toASCII(hostname.trimEnd('.')).split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes, 0, bytes.size)
        }
        out.write(0x00)                    // root label
        out.write(0x00); out.write(0x01)   // QTYPE = A
        out.write(0x00); out.write(0x01)   // QCLASS = IN
        return out.toByteArray()
    }

    /** Extract all A-record IPs from a DNS wireformat response. */
    internal fun parseDnsAnswers(msg: ByteArray): List<String> {
        val ips = mutableListOf<String>()
        try {
            if (msg.size < 12) return ips
            val qdCount = ((msg[4].toInt() and 0xFF) shl 8) or (msg[5].toInt() and 0xFF)
            val anCount = ((msg[6].toInt() and 0xFF) shl 8) or (msg[7].toInt() and 0xFF)
            var p = 12
            fun skipName() {
                while (p < msg.size) {
                    val b = msg[p].toInt() and 0xFF
                    when {
                        b == 0 -> { p += 1; return }
                        b >= 0xC0 -> { p += 2; return }  // compression pointer
                        else -> p += 1 + b
                    }
                }
            }
            repeat(qdCount) { skipName(); p += 4 }       // QTYPE + QCLASS
            repeat(anCount) {
                skipName()
                if (p + 10 > msg.size) return ips
                val type = ((msg[p].toInt() and 0xFF) shl 8) or (msg[p + 1].toInt() and 0xFF)
                val rdLen = ((msg[p + 8].toInt() and 0xFF) shl 8) or (msg[p + 9].toInt() and 0xFF)
                p += 10
                if (type == 1 && rdLen == 4 && p + 4 <= msg.size) {
                    ips.add((0..3).joinToString(".") { i -> (msg[p + i].toInt() and 0xFF).toString() })
                }
                p += rdLen
            }
        } catch (_: Exception) { /* truncated/malformed — return what we have */ }
        return ips
    }

    // ---------------------------------------------------------------------
    // Bulk pre-resolution of proxy hostnames (the urltest bootstrap fix).
    // sing-box has NO failover between DNS servers — a query goes to the one
    // server picked by rules, and if that server is blocked the resolution
    // just fails. So the fallback CHAIN lives here at the app level:
    // BoxService pre-resolves every outbound hostname through DOH_ENDPOINTS
    // and injects the answers into the config as a `hosts` DNS server, making
    // urltest independent of any single resolver's liveness.
    // System DNS is deliberately NOT used here: RKN poisons plaintext DNS,
    // and a poisoned IP baked into `hosts` would be worse than no answer.
    // ---------------------------------------------------------------------

    private const val DNS_CACHE_PREFS = "dns_prefetch"
    // With a stored answer for every name, the chain gets this long: the start
    // waits for it at most this, and a slow or blocked chain leaves the stored one.
    private const val DNS_REFRESH_BUDGET_MS = 2000L

    /**
     * Resolve [hosts] via the DoH chain, in parallel, within [budgetMs].
     * Every start asks again: a provider moves a blocked server to a new
     * address by changing its A record, and a reconnect must pick that up.
     * A name the chain does not answer in time gets its last known answer,
     * whatever its age (a blocked resolver returns nothing at all). With an
     * answer stored for every name, the chain gets [DNS_REFRESH_BUDGET_MS] at
     * most. Never throws; returns whatever subset resolved.
     *
     * [how], when given, gets a few words for each name the chain did not
     * answer with addresses now: "a stored answer" or "no answer", then what
     * each DoH server said ("…; now: 9.9.9.9 no such name, …") or that the
     * chain ran out of time.
     *
     * [via]: the network to ask by, past the VPN, for a reload while the
     * tunnel is up: the start asks before the tunnel is there, and a reload
     * must not depend on it either (a tunnel that carries nothing left every
     * DoH server silent at the reload, emulator 2026-12-02).
     */
    fun preResolveHosts(
        context: Context,
        hosts: List<String>,
        budgetMs: Long = 6000,
        how: MutableMap<String, String>? = null,
        via: android.net.Network? = null,
    ): Map<String, List<String>> {
        val unique = hosts.distinct()
        if (unique.isEmpty()) return emptyMap()
        val prefs = context.getSharedPreferences(DNS_CACHE_PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val result = HashMap<String, List<String>>()
        val said = HashMap<String, String>()

        // Stored as "ip,ip|<ms>"; the time is no longer read.
        fun cached(host: String): List<String>? {
            val raw = prefs.getString(host, null) ?: return null
            return raw.substringBefore('|').split(',').filter { it.isNotBlank() }.ifEmpty { null }
        }

        val budget = if (unique.all { cached(it) != null }) minOf(budgetMs, DNS_REFRESH_BUDGET_MS) else budgetMs
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(4, unique.size))
        try {
            val futures = unique.map { host ->
                host to pool.submit<List<DohAnswer>> { askDoHChain(host, via) }
            }
            val deadline = now + budget
            for ((host, future) in futures) {
                val left = deadline - System.currentTimeMillis()
                try {
                    val chain = future.get(maxOf(left, 100), java.util.concurrent.TimeUnit.MILLISECONDS)
                    val ips = chain.firstOrNull { it.ips.isNotEmpty() }?.ips.orEmpty()
                    if (ips.isNotEmpty()) {
                        result[host] = ips
                        prefs.edit().putString(host, ips.joinToString(",") + "|" + now).apply()
                    } else {
                        said[host] = chainWords(chain)
                    }
                } catch (_: Exception) {
                    /* timeout — stale fallback below */
                    said[host] = "no answer in $budget ms"
                }
            }
        } finally {
            pool.shutdownNow()
        }
        // Stale fallback for anything the chain could not resolve in budget.
        val answered = result.size
        for (host in unique) {
            if (host in result) continue
            val stored = cached(host)
            if (stored != null) result[host] = stored
            how?.put(host, (if (stored != null) "a stored answer" else "no answer") + "; now: " + said[host].orEmpty())
        }
        android.util.Log.i("HwidService", "preResolveHosts: ${result.size}/${unique.size} resolved (${answered} answered, ${budget} ms)")
        return result
    }

    private const val SUB_INFO_PREFS = "sub_userinfo"

    fun saveUserInfo(context: Context, profileId: Long, info: SubscriptionUserInfo?) {
        context.getSharedPreferences(SUB_INFO_PREFS, Context.MODE_PRIVATE)
            .edit().putString("p$profileId", info?.toJson()).apply()
    }

    fun loadUserInfo(context: Context, profileId: Long): SubscriptionUserInfo? {
        val s = context.getSharedPreferences(SUB_INFO_PREFS, Context.MODE_PRIVATE)
            .getString("p$profileId", null)
        return SubscriptionUserInfo.fromJson(s)
    }

    /**
     * Keep what our server said about "Russia direct" for this profile.
     * Returns whether it differs from what was kept (nothing kept = on, no
     * extra names), so only a real change asks for a reload.
     */
    fun saveRuDirect(context: Context, profileId: Long, off: Boolean, extra: List<String>): Boolean {
        val prefs = context.getSharedPreferences(SUB_INFO_PREFS, Context.MODE_PRIVATE)
        val extraText = extra.joinToString(",")
        val changed = prefs.getBoolean("rd$profileId", false) != off ||
            prefs.getString("rv$profileId", "").orEmpty() != extraText
        if (changed) {
            prefs.edit().putBoolean("rd$profileId", off).putString("rv$profileId", extraText).apply()
        }
        return changed
    }

    /**
     * Keep the generation the key's last download carried (bg/GenerationWatch); none (a key of
     * another service, or our server with the signal off) forgets it, and the key takes no part.
     */
    fun saveGeneration(context: Context, profileId: Long, generation: Long?) {
        val edit = context.getSharedPreferences(SUB_INFO_PREFS, Context.MODE_PRIVATE).edit()
        if (generation == null) edit.remove("g$profileId") else edit.putLong("g$profileId", generation)
        edit.apply()
    }

    fun loadGeneration(context: Context, profileId: Long): Long? {
        val prefs = context.getSharedPreferences(SUB_INFO_PREFS, Context.MODE_PRIVATE)
        return if (prefs.contains("g$profileId")) prefs.getLong("g$profileId", 0) else null
    }

    private const val GENERATION_TIMEOUT_MS = 5_000

    /**
     * Ask our key server, then its mirror, for the generation: past the VPN when there is one to
     * go past, with a short wait. Null on any failure: the next poll asks again.
     */
    internal fun fetchGeneration(): com.vpn4tv.app.bg.GenerationWatch.Answer? {
        // The mirror that worked within the day, too, but no search for others: this question can wait for the
        // next download of the key, which finds a way ([fetchSubscription]).
        val door = Mirrors.lastDoor()?.let { it.base + "/gen" }
        for (endpoint in listOfNotNull(door) + endpointsWithMirror("https://api.vpn4tv.com/gen")) {
            try {
                val conn = open(endpoint, pastVpnNetwork(), chain = true) {
                    it.connectTimeout = GENERATION_TIMEOUT_MS
                    it.readTimeout = GENERATION_TIMEOUT_MS
                    it.setRequestProperty("User-Agent", "VPN4TV-Native/${BuildConfig.VERSION_NAME}")
                }
                try {
                    if (conn.responseCode != 200) continue
                    val text = conn.inputStream.use { input ->
                        val buf = ByteArray(256)
                        val n = input.read(buf)
                        if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
                    }
                    com.vpn4tv.app.bg.GenerationWatch.parse(text)?.let { return it }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) {
                // Passed over: the mirror is asked next, and the next poll asks both again.
            }
        }
        return null
    }

    /** Our server turned "Russia direct" off for this profile. */
    fun ruDirectOff(context: Context, profileId: Long): Boolean =
        context.getSharedPreferences(SUB_INFO_PREFS, Context.MODE_PRIVATE).getBoolean("rd$profileId", false)

    /** Names our server keeps on the VPN for this profile, besides the built-in exceptions. */
    fun ruVpnExtra(context: Context, profileId: Long): List<String> =
        context.getSharedPreferences(SUB_INFO_PREFS, Context.MODE_PRIVATE)
            .getString("rv$profileId", "").orEmpty()
            .split(',').filter { it.isNotEmpty() }

    /**
     * `a.ru, b.su` → domain_suffix values: lower case, letters, digits, dots
     * and dashes only, at most 500 of them. Anything else is dropped.
     */
    internal fun parseNameList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val name = Regex("^\\.?[a-z0-9-]+(\\.[a-z0-9-]+)*$")
        return raw.split(',')
            .map { it.trim().lowercase() }
            .filter { it.length in 1..253 && name.matches(it) }
            .distinct()
            .take(500)
    }

    /**
     * The `profile-title` header may be plain UTF-8 or `base64:<payload>`,
     * where the payload is base64(utf-8). Hiddify uses the base64 form for
     * titles that contain characters the HTTP spec doesn't allow unescaped.
     */
    private fun decodeTitleHeader(raw: String?): String? {
        val trimmed = raw?.trim()
        if (trimmed.isNullOrEmpty()) return null
        if (!trimmed.startsWith("base64:", ignoreCase = true)) return trimmed
        return try {
            val payload = trimmed.removePrefix("base64:").removePrefix("BASE64:").trim()
            String(Base64.decode(payload, Base64.DEFAULT), Charsets.UTF_8).trim().ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    /** Parses `upload=N; download=N; total=N; expire=epoch_sec` into fields. */
    private fun parseUserInfo(raw: String?): SubscriptionUserInfo? {
        val trimmed = raw?.trim()
        if (trimmed.isNullOrEmpty()) return null
        val pairs = trimmed.split(";")
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) null
                else part.substring(0, eq).trim().lowercase() to part.substring(eq + 1).trim()
            }
            .toMap()
        return SubscriptionUserInfo(
            upload = pairs["upload"]?.toLongOrNull(),
            download = pairs["download"]?.toLongOrNull(),
            total = pairs["total"]?.toLongOrNull(),
            expireEpochSec = pairs["expire"]?.toLongOrNull(),
        )
    }
}
