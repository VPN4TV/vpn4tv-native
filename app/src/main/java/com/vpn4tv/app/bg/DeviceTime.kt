package com.vpn4tv.app.bg

import android.content.Context
import android.content.res.Resources
import android.os.SystemClock
import android.provider.Settings
import com.vpn4tv.app.BuildConfig
import com.vpn4tv.app.converter.ConfigGenerator
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/**
 * The device's clock while the VPN is on.
 *
 * Most TVs have no battery for their clock. After a power cut one comes up with an old date (the day its firmware was
 * made), and the router, switched on at the same moment, has no internet yet: Android's first time request fails, and
 * the VPN connects by itself. From then on every request went into the tunnel, where by such a clock it could not be
 * answered: a server that carries TCP only (naive) refuses UDP, and for any other the time server's name was asked over
 * DoH through the tunnel, whose certificate is "not yet valid". Android asks three times, a minute apart, and then again
 * in 18 hours. So the clock stayed wrong and no site or app opened until the person switched the VPN off (report HMFVY8,
 * 2026-12-30, Android 14; the same on the emulator with a naive and with a REALITY server).
 *
 * Hence [applyTo]: in every profile the device's time requests go past the tunnel, and so do the lookups of the names
 * they go to. Nothing in them is the user's: the provider sees that a device sets its clock, as it does without the VPN.
 *
 * What the app decided by the old clock is decided again once the clock is set ([bigShift], BoxService.clockSet).
 */
object DeviceTime {
    /** Time servers by name. The device's own come first ([systemServers]); these are Android's and the usual ones of vendors. */
    private val NAMES = listOf("time.android.com", "time.google.com")
    private val SUFFIXES = listOf("ntp.org")

    /** A clock set by less than this changes nothing for certificates: a zone, a drift, a minute put right by hand. */
    private const val BIG_SHIFT_MS = 24 * 60 * 60 * 1000L

    /**
     * [json], a config of ours, with the time requests past the tunnel: NTP (UDP 123) goes direct, ahead of any rule that
     * sends UDP elsewhere, refuses it or resolves its names through the tunnel, and the names of time servers ([servers]
     * and the usual ones) are asked of dns-direct, ahead of FakeDNS. dns-direct needs no clock here: with a wrong one no
     * DoH answers the start-up probe, and it becomes the plain server that did (DnsProber).
     * A config without "direct" and dns-direct (a foreign one, imported as is) comes back unchanged.
     */
    fun applyTo(json: String, servers: List<String>): String {
        val root = JSONObject(json)
        val dns = root.optJSONObject("dns") ?: return json
        val route = root.optJSONObject("route") ?: return json
        if (!has(root.optJSONArray("outbounds"), "direct") || !has(dns.optJSONArray("servers"), "dns-direct")) return json

        val routeRules = route.optJSONArray("rules") ?: JSONArray()
        if ((0 until routeRules.length()).none { isTimeRule(routeRules.optJSONObject(it)) }) {
            // Right after the sniff and hijack-dns that open the list.
            val at = (0 until routeRules.length()).firstOrNull { i ->
                routeRules.optJSONObject(i)?.optString("action") !in setOf("sniff", "hijack-dns")
            } ?: routeRules.length()
            route.put("rules", insert(routeRules, at, ConfigGenerator.ntpDirectRule()))
        }

        val dnsRules = dns.optJSONArray("rules") ?: JSONArray()
        // Behind the rules for the proxies' own names, ahead of everything that answers apps.
        val at = (0 until dnsRules.length()).firstOrNull { i ->
            dnsRules.optJSONObject(i)?.let { it.has("outbound") || it.optString("server") == "dns-hosts" } != true
        } ?: dnsRules.length()
        dns.put(
            "rules",
            insert(
                dnsRules, at,
                JSONObject()
                    .put("domain", JSONArray((servers + NAMES).distinct()))
                    .put("domain_suffix", JSONArray(SUFFIXES))
                    .put("server", "dns-direct"),
            ),
        )
        return root.toString()
    }

    private fun isTimeRule(rule: JSONObject?): Boolean = rule != null && rule.optInt("port") == 123 &&
        rule.optString("network") == "udp" && rule.optString("outbound") == "direct"

    private fun has(array: JSONArray?, tag: String): Boolean =
        array != null && (0 until array.length()).any { array.optJSONObject(it)?.optString("tag") == tag }

    /** org.json has no insert-at-index; rebuild the array. */
    private fun insert(array: JSONArray, at: Int, item: JSONObject): JSONArray {
        val out = JSONArray()
        for (i in 0 until at) out.put(array.get(i))
        out.put(item)
        for (i in at until array.length()) out.put(array.get(i))
        return out
    }

    /**
     * The names of the time servers this device asks: the global setting where a vendor or a user left one, and the
     * system's own list (one name up to Android 13, a list of ntp:// addresses since 14). Empty when none can be read.
     */
    fun systemServers(context: Context): List<String> {
        val named = ArrayList<String>()
        runCatching { Settings.Global.getString(context.contentResolver, "ntp_server")?.let(named::add) }
        val system = Resources.getSystem()
        runCatching { system.getIdentifier("config_ntpServers", "array", "android").takeIf { it != 0 }?.let { named += system.getStringArray(it) } }
        runCatching { system.getIdentifier("config_ntpServer", "string", "android").takeIf { it != 0 }?.let { named += system.getString(it) } }
        return hosts(named)
    }

    /** Host names out of "name", "name:port", "ntp://name:port" and lists of those joined by "|"; addresses need no lookup. */
    internal fun hosts(servers: List<String>): List<String> = servers.asSequence()
        .flatMap { it.split('|') }
        .map { it.trim().removePrefix("ntp://").substringBefore('/').substringBefore(':').lowercase(Locale.US).trimEnd('.') }
        .filter { host -> host.matches(Regex("[a-z0-9]([a-z0-9.-]*[a-z0-9])?")) && host.any { it in 'a'..'z' } && '.' in host }
        .distinct().toList()

    /** The clock says a moment before this app was built: it is wrong for certain. */
    fun wrong(now: Long = System.currentTimeMillis(), built: Long = BuildConfig.SOURCE_TIME * 1000): Boolean = now < built

    /** What the clock said when the device was switched on; it moves only when the clock is set. */
    fun zero(now: Long = System.currentTimeMillis(), up: Long = SystemClock.elapsedRealtime()): Long = now - up

    /** The clock was set by a day or more: certificates that were refused are good now, or the other way round. */
    fun bigShift(before: Long, after: Long): Boolean = abs(after - before) >= BIG_SHIFT_MS

    /** "the clock was set: it was 203 days behind". */
    fun shiftWords(before: Long, after: Long): String {
        val days = abs(after - before) / BIG_SHIFT_MS
        return "the clock was set: it was $days ${if (days == 1L) "day" else "days"} ${if (after > before) "behind" else "ahead"}"
    }

    /** For "Send to support": whether Android sets the clock over the network, and whom it asks. */
    fun line(context: Context): String {
        val automatic = Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME, -1)
        val how = when (automatic) { 1 -> "set over the network"; 0 -> "set by hand"; else -> "?" }
        return "clock: $how, asks ${systemServers(context).joinToString(", ").ifEmpty { "?" }}" + if (wrong()) "; WRONG, earlier than this app" else ""
    }
}
