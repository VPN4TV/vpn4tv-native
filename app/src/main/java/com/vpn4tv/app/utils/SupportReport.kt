package com.vpn4tv.app.utils

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.vpn4tv.app.Application
import com.vpn4tv.app.BuildConfig
import com.vpn4tv.app.bg.BoxService
import com.vpn4tv.app.bg.DefaultNetworkMonitor
import com.vpn4tv.app.bg.NetworkReport
import com.vpn4tv.app.bg.NetworkWatch
import com.vpn4tv.app.bg.OutsideVpnGuard
import com.vpn4tv.app.bg.ServerNames
import com.vpn4tv.app.constant.Status
import com.vpn4tv.app.converter.HwidService
import com.vpn4tv.app.database.Settings
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * "Send to support" on the Logs screen (a TV's since 5.6.6, a phone's since
 * 5.7.1: one report and one set of steps everywhere): the log as the screen has it, the
 * app's own notes (SupportNotes) and the state of the device's networks go to
 * bell.a4e.ar/crash as a report of the kind "user-report", under a short code
 * the customer gives to support. The same contract as the Apple apps'
 * ReportUploader.sendUserReport: the code in X-Report and in the body, the
 * body in "===== name =====" parts (vpn4tv.json, app.txt, log.txt), which the
 * analyzer on bell reads; keys, links' paths, UUIDs and the installation ID
 * taken out, and nothing the person typed.
 *
 * Why: a TV has no Share, and a photo of its Logs screen shows the newest
 * lines only (support case of 2026-11-21: four days of photos, and how the
 * session began was never seen).
 *
 * The report must leave a device whose tunnel carries nothing, which is the
 * case it is for: it goes past the VPN first, by the network the core goes out
 * by, then the app's usual way. When neither works it is kept and goes by
 * itself after the next stop or start of the VPN and at the next launch; the
 * code is shown either way.
 */
object SupportReport {
    private const val TAG = "SupportReport"
    private const val KIND = "user-report"

    /** Without 0/O and 1/I: read off a TV screen. The Apple apps' alphabet. */
    internal const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    internal const val CODE_LENGTH = 6
    internal const val MAX_LOG_CHARS = 400_000

    private const val DIR = "support-reports"
    private const val KEPT_FILES = 3
    private const val KEPT_MS = 7L * 24 * 3600 * 1000
    private const val ATTEMPT_MS = 20_000L

    /** [Saved]: no way to the receiver now, the report waits on the device. [Failed]: it could not be kept either. */
    enum class Outcome { Sent, Saved, Failed }

    data class Result(val code: String, val outcome: Outcome)

    internal fun newCode(random: java.util.Random): String =
        String(CharArray(CODE_LENGTH) { CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)] })

    /**
     * Blocking, up to a minute without a network: off the main thread.
     * [logLines]: the Logs screen's lines of every level, oldest first.
     */
    fun send(context: Context, logLines: List<String>): Result {
        val code = newCode(java.security.SecureRandom())
        val build: (List<String>) -> String
        val body = try {
            val about = describe(context, code, logLines.size)
            val state = state(context)
            val notes = SupportNotes.snapshot()
            val previousRun = withItsEnd(SessionJournal.previousRun(), ExitReasons.recent(context))
            val hwid = hwid(context)
            build = { more -> body(about, state + more, notes, logLines, hwid, previousRun) }
            build(emptyList())
        } catch (t: Throwable) {
            Log.w(TAG, "report not built: ${t.message}")
            return Result(code, Outcome.Failed)
        }
        val why = ArrayList<String>()
        if (upload(body, code, why)) {
            // It went, but not by the first way: the next report says so.
            if (why.isNotEmpty()) SupportNotes.add("report $code went, after: ${why.joinToString("; ")}")
            return Result(code, Outcome.Sent)
        }
        // Kept with why it could not go at once: how the device's ways out failed is what support asks next.
        val line = "not sent at once: ${why.joinToString("; ")}"
        SupportNotes.add("report $code kept, $line")
        val kept = try {
            build(listOf(line))
        } catch (t: Throwable) {
            body
        }
        return Result(code, if (save(context, code, kept)) Outcome.Saved else Outcome.Failed)
    }

    // ---- what goes

    /** The whole report. [hwid]: the installation ID, taken out wherever a line has it. */
    internal fun body(
        context: Map<String, Any?>,
        state: List<String>,
        notes: List<String>,
        log: List<String>,
        hwid: String?,
        previousRun: List<String> = emptyList(),
    ): String {
        val json = JSONObject()
        context.forEach { (key, value) -> if (value != null) json.put(key, value) }
        // The app's previous run as the storage kept it (SessionJournal): after a restart it is all there is.
        val previous = if (previousRun.isEmpty()) emptyList() else listOf("", PREVIOUS_RUN) + previousRun
        val app = (state + "" + notes + previous).map { scrub(it, hwid) ?: SECRET_LEFT_OUT }.joinToString("\n")
        val lines = log.mapNotNull { scrub(it, hwid) }.joinToString("\n").takeLast(MAX_LOG_CHARS)
        return part("vpn4tv.json", json.toString()) +
            part("app.txt", app) +
            part("log.txt", lines.ifEmpty { "(no log: the VPN is off or the log is empty)" })
    }

    internal const val SECRET_LEFT_OUT = "(a line with a secret left out)"
    private const val MAX_EXITS = 8
    internal const val PREVIOUS_RUN = "—— the app's previous run, as the device's storage kept it ——"

    internal fun part(name: String, text: String): String = "===== $name =====\n$text\n\n"

    private val secretLine = Regex(
        """"(password|uuid|private_key|pre_shared_key|secret|short_id|public_key|auth|token|psk|reserved|obfs-password|auth_str)"\s*:""",
        RegexOption.IGNORE_CASE,
    )
    private val keyUri = Regex(
        """\b(vless|vmess|trojan|ss|ssr|ssconf|hy2|hysteria2?|tuic|naive\+https|tt|wg|awg|amneziawg|vpn|olcrtc|vpn4tv)://\S+""",
        RegexOption.IGNORE_CASE,
    )
    private val linkPath = Regex("""\b(https?://[^/\s"']+)[^\s"']*""", RegexOption.IGNORE_CASE)
    private val uuid = Regex("""\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""")
    private val ansi = Regex("\u001B\\[[0-9;]*m")

    /**
     * A line as it may leave the device: null when it carries a secret field;
     * keys, UUIDs, the paths of links (a key's link holds its token) and the
     * installation ID taken out. The sites are out already (LogPrivacy).
     */
    internal fun scrub(line: String, hwid: String?): String? {
        if (secretLine.containsMatchIn(line)) return null
        var text = ansi.replace(line, "")
        text = keyUri.replace(text) { "<${it.groupValues[1]} key>" }
        text = linkPath.replace(text) { "${it.groupValues[1]}/…" }
        text = uuid.replace(text, "<uuid>")
        if (hwid != null && hwid.length >= 6) text = text.replace(hwid, "<device id>")
        return text
    }

    private fun hwid(context: Context): String? = try {
        HwidService.getHwid(context)
    } catch (e: Exception) {
        null
    }

    /** vpn4tv.json: who sent it, from what. */
    private fun describe(context: Context, code: String, logLines: Int): Map<String, Any?> = linkedMapOf(
        "kind" to KIND,
        "client" to "android",
        "app" to BuildConfig.VERSION_NAME,
        "build" to BuildConfig.VERSION_CODE.toString(),
        "os" to "android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        "model" to "${Build.MANUFACTURER} ${Build.MODEL}",
        "core" to coreVersion(),
        "process" to "app",
        "code" to code,
        "tunnel" to (BoxService.globalStatus.value ?: Status.Stopped).name.lowercase(Locale.US),
        "logLines" to logLines,
        "tv" to context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK),
        "abi" to Build.SUPPORTED_ABIS.firstOrNull(),
        // Google Play's pre-launch robot (Firebase Test Lab) presses every button after each upload to a test track:
        // its reports are marked so the analyzer on bell and the head skip them (2TCBMP, Pixel 5, 2026-12-04).
        "testLab" to (android.provider.Settings.System.getString(context.contentResolver, "firebase.test.lab") == "true"),
        // The firmware and its kernel: cases of one kind are told apart by them (a kernel before 5.7 does not let
        // an app tie a socket to an interface, see NetworkReport), and a TV's second user has networks of its own.
        "firmware" to Build.FINGERPRINT,
        "kernel" to kernel(),
        "user" to android.os.Process.myUid() / 100_000,
    )

    private fun kernel(): String? = try {
        android.system.Os.uname().release
    } catch (t: Throwable) {
        null
    }

    // A broken install has no native library: an Error, not an Exception.
    private fun coreVersion(): String? = try {
        io.nekohasekai.libbox.Libbox.version()?.value
    } catch (t: Throwable) {
        null
    }

    /** The device as it is at this moment, a line each; a line that cannot be read says so and the rest go on. */
    private fun state(context: Context): List<String> {
        val lines = ArrayList<String>()
        fun line(make: () -> String?) {
            try {
                make()?.let(lines::add)
            } catch (t: Throwable) {
                lines.add("(not read: ${t.javaClass.simpleName})")
            }
        }
        val now = System.currentTimeMillis()
        val status = BoxService.globalStatus.value ?: Status.Stopped
        line { "now: ${clock(now, TimeZone.getTimeZone("UTC"))} UTC, on the device ${clock(now, TimeZone.getDefault())} (${offset(now)})" }
        line { com.vpn4tv.app.bg.DeviceTime.line(context) }
        line {
            val app = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                ", the app for ${span(SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime())}"
            } else {
                ""
            }
            "up: the device for ${span(SystemClock.elapsedRealtime())}$app"
        }
        line {
            val alwaysOn = BoxService.alwaysOn.value?.let { if (it.lockdown) ", always-on with lockdown" else ", always-on" }.orEmpty()
            val mode = if (BoxService.proxyMode) "proxy" else "vpn"
            val next = if (BoxService.proxyMode != Settings.isProxyMode) " (the other from the next start on)" else ""
            "vpn: ${status.name.lowercase(Locale.US)}, mode $mode$next$alwaysOn"
        }
        line { OwnTraffic.line() }
        line {
            BoxService.lastError.value?.let { error ->
                "last error: ${error.reason.name}" + error.detail?.let { ": ${LogPrivacy.redactLinks(it)}" }.orEmpty()
            }
        }
        line {
            // What the system gives this app itself: the VPN while it is up. "blocked": the system keeps
            // the app off the network (another app's always-on VPN with lockdown, Data Saver, a firewall).
            val connectivity = Application.connectivity
            val own = connectivity.activeNetwork?.let { NetworkReport.facts(it) }?.let(NetworkReport::describe) ?: "none"
            @Suppress("DEPRECATION")
            val state = connectivity.activeNetworkInfo?.detailedState?.name?.lowercase(Locale.US)
            val saver = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                null
            } else {
                when (connectivity.restrictBackgroundStatus) {
                    android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED -> "off"
                    android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED -> "on, the app exempt"
                    else -> "on"
                }
            }
            "the app's own default: $own" + state?.let { ", $it" }.orEmpty() + saver?.let { "; data saver $it" }.orEmpty()
        }
        // With the VPN on, the network the core was told; without it, the system's own default.
        // Some multi-user TVs refuse the question (DefaultNetworkListener): the lines below then say "none".
        val network = try {
            if (status == Status.Stopped) Application.connectivity.activeNetwork else DefaultNetworkMonitor.defaultNetwork
        } catch (t: Throwable) {
            null
        }
        line { NetworkReport.lineFor(network).first + if (status == Status.Stopped) " [the system's default]" else " [told to the core]" }
        line { NetworkReport.interfacesLine() }
        line { NetworkReport.routeCheck(network).first }
        line { NetworkWatch.given }
        line {
            val perApp = if (!Settings.perAppProxyEnabled) {
                "off"
            } else if (!Settings.perAppProxyActive()) {
                // «Only the chosen» with nothing chosen: the tunnel takes everything (bg/PerAppMode).
                "off(include, nothing chosen)"
            } else {
                val mode = if (Settings.getEffectivePerAppProxyMode() == Settings.PER_APP_PROXY_INCLUDE) "include" else "exclude"
                "$mode(${Settings.getEffectivePerAppProxyList().size})"
            }
            "settings: fakeDns=${Settings.fakeDns}" + (if (BoxService.fakeDnsAutoDisabled) "(off for the session)" else "") +
                " perApp=$perApp allThroughVpn=${Settings.allThroughVpn} bypassLan=${Settings.bypassLan}" +
                " allowBypass=${Settings.allowBypass} autoConnect=${Settings.autoConnectOnBoot}" +
                " restartAfterKill=${Settings.restartAfterKill}" +
                (if (OutsideVpnGuard.ownerLookupBroken) " tunGuard=off(the system names no owners)" else "")
        }
        line {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return@line null
            // The mode only: the name of a private DNS server can be a personal one.
            "private dns: ${android.provider.Settings.Global.getString(context.contentResolver, "private_dns_mode") ?: "not set"}"
        }
        // Which DNS the core asks, and what the start-up probe found: a probe made without a network used to
        // leave plain DNS through the tunnel for hours, and the report could not say so (3HMEZK, 2026-12-26).
        line {
            "dns: ${BoxService.dnsInUse ?: "no start in this process"}; " +
                DnsProber.describe(DnsProber.result, System.currentTimeMillis())
        }
        // How the app's process ended before, by Android's record: who ended the VPN (reports M96RJ5 and LS39HL,
        // 2026-12-03: TCL's guard, which the report could not name).
        try {
            lines.addAll(exitLines(context))
        } catch (t: Throwable) {
            lines.add("(exits not read: ${t.javaClass.simpleName})")
        }
        // The xray bridge's own warnings and failures, read before the check below connects to it.
        try {
            lines.addAll(xrayLines(io.nekohasekai.libbox.Libbox.xrayProblems().orEmpty()))
        } catch (t: Throwable) {
            lines.add("(xray's lines not read: ${t.javaClass.simpleName})")
        }
        if (status != Status.Stopped) line { com.vpn4tv.app.bg.BridgeCheck.reportLine(Settings.xrayPortBase) }
        try {
            lines.addAll(serverNames(status))
        } catch (t: Throwable) {
            lines.add("(server names not read: ${t.javaClass.simpleName})")
        }
        try {
            lines.addAll(keyLines())
        } catch (t: Throwable) {
            lines.add("(keys not read: ${t.javaClass.simpleName})")
        }
        return lines
    }

    /**
     * Each key: where it came from and the label of its servers, so the head finds the person by the report's code
     * and the bot can ask what does not work (owner, 2026-12-04: «у нас же там есть имена ключей, в них последние 6
     * цифр тг ид», «тогда надо помечать еще, гп-покупка, или тг»). No links, no passwords: the source, the label (the
     * last six digits of the Telegram id in our servers' names, «DE11 · 123456»), the servers' short names.
     */
    private fun keyLines(): List<String> {
        val selected = Settings.selectedProfile
        val profiles = kotlinx.coroutines.runBlocking { com.vpn4tv.app.database.ProfileManager.list() }
        if (profiles.isEmpty()) return listOf("keys: none")
        return profiles.map { p ->
            val url = p.typed.remoteURL
            val bought = com.vpn4tv.app.billing.PlayKeys.boughtFor(url)
            val source = when {
                bought != null -> "play" + (bought.orderId?.let { " (order $it)" } ?: "")
                OUR_KEY.containsMatchIn(url) -> "bot"
                com.vpn4tv.app.converter.KeyPage.read(url) != null -> "own (key page)"
                else -> "own"
            }
            val tags = runCatching { tagsOf(JSONObject(File(p.typed.path).readText())) }.getOrDefault(emptyList())
            keyLine(p.name, source, tags, p.id == selected)
        }
    }

    private val OUR_KEY = Regex("""^https://(api\.vpn4tv\.com|bell\.a4e\.ar)/configs/""")

    private fun tagsOf(config: JSONObject): List<String> {
        val tags = ArrayList<String>()
        for (section in listOf("outbounds", "endpoints")) {
            val items = config.optJSONArray(section) ?: continue
            for (i in 0 until items.length()) items.optJSONObject(i)?.optString("tag")?.takeIf { it.isNotEmpty() }?.let(tags::add)
        }
        return tags
    }

    /** «key "VPN4TV Premium" (selected): source: bot; label 123456; servers: DE11 DE11N EE13H». */
    internal fun keyLine(name: String, source: String, tags: List<String>, selected: Boolean): String {
        val ours = tags.mapNotNull { LABELLED.matchEntire(it.trim()) }
        val labels = ours.map { it.groupValues[2] }.distinct()
        val servers = ours.map { it.groupValues[1].trim().split(' ').first() }.distinct()
        val label = if (labels.isEmpty()) "none" else labels.joinToString(",")
        val list = if (servers.isEmpty()) "" else "; servers: " + servers.joinToString(" ")
        return "key \"$name\"" + (if (selected) " (selected)" else "") + ": source: $source; label $label$list"
    }

    private val LABELLED = Regex("""^(.+?) · (\d{6})$""")

    /** The exits Android recorded for the app, newest first, with who ended each when the record says it. */
    private fun exitLines(context: Context): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return listOf("exits Android recorded: none kept before Android 11")
        val exits = ExitReasons.recent(context, MAX_EXITS)
        if (exits.isEmpty()) return listOf("exits Android recorded: none")
        val zone = TimeZone.getDefault()
        return listOf("exits Android recorded, newest first (the device's clock):") +
            exits.map { "  " + ExitReasons.reportLine(it) { at -> clock(at, zone) } }
    }

    /**
     * The previous run's record with Android's record of its end after the "ended" line: the first exit after the
     * run last wrote is that process's end. Unchanged when the device restarted or nothing is recorded.
     */
    internal fun withItsEnd(
        previousRun: List<String>,
        exits: List<ExitReasons.Exit>,
        zone: TimeZone = TimeZone.getDefault(),
    ): List<String> {
        val end = previousRun.lastOrNull()?.takeIf { it.startsWith("— ended: ") && !it.contains("restarted") } ?: return previousRun
        val written = SessionJournal.writtenAt(previousRun) ?: return previousRun
        val exit = ExitReasons.firstSince(exits, written) ?: return previousRun
        return previousRun + ("— Android's record of that end: " + ExitReasons.reportLine(exit) { clock(it, zone) } + " —")
    }

    /** The config's server names and what the DNS servers say about them now (ServerNames), past the VPN while it is up. */
    private fun serverNames(status: Status): List<String> {
        val running = BoxService.lastConfig
        val (config, source) = when {
            running != null && status != Status.Stopped -> running to "the running config"
            running != null -> running to "the config of the last start"
            else -> {
                val path = kotlinx.coroutines.runBlocking { com.vpn4tv.app.database.ProfileManager.get(Settings.selectedProfile) }?.typed?.path
                path?.let { File(it) }?.takeIf { it.exists() }?.readText() to "the saved config"
            }
        }
        val (network, way) = when {
            status == Status.Stopped -> null to "asked without the VPN"
            BoxService.proxyMode -> null to "asked the app's usual way (proxy mode)"
            else -> DefaultNetworkMonitor.defaultNetwork?.let { it to "asked past the VPN" }
                ?: (null to "asked through the VPN (the core was told no network)")
        }
        return ServerNames.reportLines(config, source, network, way)
    }

    private val xrayName = Regex("""\b(?:[A-Za-z0-9-]+\.)+[A-Za-z]{2,}\b""")
    private val xrayAddress4 = Regex("""\b(?!127\.)(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val xrayAddress6 = Regex("""\[[0-9A-Fa-f]*:[0-9A-Fa-f:.%]*\]""")

    /**
     * Xray's lines for the report ("xray: 17:39:30 [Warning] …"): names and
     * addresses taken out but the loopback's (the bridge's own ports), since
     * xray names the sites it carries; ports kept.
     */
    internal fun xrayLines(text: String): List<String> = text.lines().filter { it.isNotBlank() }.map { line ->
        var clean = xrayName.replace(line, "<name>")
        clean = xrayAddress6.replace(clean, "[<address>]")
        clean = xrayAddress4.replace(clean, "<address>")
        "xray: $clean"
    }

    private fun clock(at: Long, zone: TimeZone): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = zone }.format(Date(at))

    private fun offset(at: Long): String {
        val minutes = TimeZone.getDefault().getOffset(at) / 60_000
        return String.format(Locale.US, "UTC%+03d:%02d", minutes / 60, Math.abs(minutes % 60))
    }

    internal fun span(ms: Long): String {
        val minutes = ms / 60_000
        return if (minutes < 60) "${minutes} min" else "${minutes / 60} h ${minutes % 60} min"
    }

    // ---- how it goes

    /** [why]: gets a few words for each way that failed. */
    private fun upload(body: String, code: String, why: MutableList<String>? = null): Boolean {
        val bridges = try {
            Application.application.sessionBridges()
        } catch (e: Exception) {
            ""
        }
        fun attempt(way: String, endpoint: String? = null, open: (java.net.URL) -> java.net.URLConnection): Boolean {
            val reason = AtomicReference<String?>()
            val sent = within(ATTEMPT_MS) {
                if (endpoint == null) CrashUpload.post(body, bridges, KIND, code, failed = { reason.set(it) }, open = open)
                else CrashUpload.post(body, bridges, KIND, code, failed = { reason.set(it) }, endpoint = endpoint, open = open)
            }
            if (sent) return true
            why?.add("$way: ${reason.get()?.let(::withoutAddresses) ?: "no answer in ${ATTEMPT_MS / 1000} s"}")
            return false
        }
        // Past the VPN, by the network the core goes out by: a tunnel that
        // carries nothing must not hold the report that says so. The VPN's own
        // app may tie a socket to that network (as it may protect one).
        val vpnUp = BoxService.globalStatus.value != Status.Stopped
        if (vpnUp) {
            val network = DefaultNetworkMonitor.defaultNetwork
            if (network == null) {
                why?.add("past the VPN: the core was told no network")
            } else if (attempt("past the VPN") { network.openConnection(it) }) {
                return true
            }
        }
        // The app's own way out (through the VPN while it is up), with the key download's ways around a dead DNS.
        if (attempt(if (vpnUp) "through the VPN" else "without the VPN") {
                HwidService.openConnectionWithDnsFallbackPublic(it.toString())
            }
        ) {
            return true
        }
        // bell is shut here: the report that would say so goes in by another door of the signed list.
        HwidService.refreshMirrors()
        return com.vpn4tv.app.converter.Mirrors.addresses("/crash").any { door ->
            attempt("by ${java.net.URL(door).host}", door) { HwidService.openConnectionPastOurVpn(it.toString()) }
        }
    }

    private val address4 = Regex("""(?<![0-9.])(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?![0-9.])""")
    private val address6 = Regex("""(?<![0-9a-fA-F:])(?:[0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F]{0,4}(?:%[0-9a-zA-Z]+)?(?![0-9a-fA-F:])""")

    /**
     * An error's words without the addresses in them: "failed to connect to bell.a4e.ar/<address> (port 443) from /<address>".
     * A port after an address stays: in "<address>:443: connection refused" the ":443:" is not an IPv6 address
     * (one never ends in a single colon).
     */
    internal fun withoutAddresses(text: String): String = address6.replace(address4.replace(text, "<address>")) {
        if (it.value.endsWith(":") && !it.value.endsWith("::")) it.value else "<address>"
    }

    // A name that does not resolve can hold a connection well past its timeouts. An attempt that outlives
    // its time counts as failed; should it get through after all, the kept copy goes again under the same code.
    private fun within(ms: Long, attempt: () -> Boolean): Boolean {
        val done = AtomicBoolean(false)
        val thread = Thread {
            done.set(
                try {
                    attempt()
                } catch (t: Throwable) {
                    false
                },
            )
        }.apply { name = "support-report"; isDaemon = true; start() }
        thread.join(ms)
        return done.get()
    }

    // ---- kept until there is a way

    private fun dir(context: Context) = File(context.filesDir, DIR)

    private fun save(context: Context, code: String, body: String): Boolean = try {
        val dir = dir(context).apply { mkdirs() }
        File(dir, "$code.txt").writeText(body)
        // The newest few: a person pressing the button over and over must not fill the storage.
        dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(KEPT_FILES).forEach { it.delete() }
        true
    } catch (e: Exception) {
        Log.w(TAG, "report not kept: ${e.message}")
        false
    }

    /** A few seconds from now, on a thread of its own: after a stop or a start the network takes a moment. */
    fun retryPendingLater(context: Context) {
        val app = context.applicationContext
        Thread {
            try {
                Thread.sleep(5000)
                retryPending(app)
            } catch (t: Throwable) {
                Log.w(TAG, "retry failed: ${t.message}")
            }
        }.apply { name = "support-report-retry"; isDaemon = true; start() }
    }

    /** Sends what [send] had to keep, oldest first; a report a week old is dropped. Blocking. */
    @Synchronized
    fun retryPending(context: Context) {
        val files = dir(context).listFiles { file -> file.isFile && file.name.endsWith(".txt") } ?: return
        for (file in files.sortedBy { it.lastModified() }) {
            if (System.currentTimeMillis() - file.lastModified() > KEPT_MS) {
                file.delete()
                continue
            }
            if (!upload(file.readText(), file.name.removeSuffix(".txt"))) return // no way now: the rest wait too
            file.delete()
            Log.i(TAG, "a kept report has gone")
        }
    }
}
