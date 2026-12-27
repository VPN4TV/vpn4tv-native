package com.vpn4tv.app.bg

import org.json.JSONArray
import org.json.JSONObject

/**
 * A start without the one server the core could not set up.
 *
 * The core builds every outbound of the config before it starts anything, and the first that fails ends the
 * whole start: «initialize outbound[3]: invalid public_key» left a subscription of six servers dead because of
 * one entry (report 3UAWQN, 2026-12-25: another provider's key with a placeholder server whose REALITY key was
 * empty). The parser now drops what it can tell in advance (ProxyParser.usableReality); this is for the rest of
 * that class, whatever the core refuses in one server: the start is tried again without it, and the user is
 * told that a server was left out.
 */
object OutboundSkip {
    /** No more servers than this are left out of one start: beyond it the key itself is wrong, and the error is shown. */
    const val MAX = 8

    // The core's words: «initialize outbound[3]: invalid public_key» when it sets a server up, «decode config:
    // outbounds[3].transport: unknown transport type: xhttp» when it reads the config (taken from the core itself).
    private val REFUSAL = Regex("""(?:initialize outbound|\boutbounds)\[(\d+)](?:\.([^\s:]+))?(?:: (.*))?""", RegexOption.DOT_MATCHES_ALL)
    private val GROUPS = setOf("selector", "urltest")
    private val NOT_SERVERS = GROUPS + setOf("direct", "block", "dns")

    /** Which outbound of the config the core refused, by its error; null for any other error. */
    fun failedIndex(error: String?): Int? = error?.let { REFUSAL.find(it)?.groupValues?.get(1)?.toIntOrNull() }

    /** The core's own words about that outbound, for a note. */
    fun reason(error: String?): String {
        val (_, _, field, words) = error?.let { REFUSAL.find(it)?.groupValues } ?: return error.orEmpty().take(160)
        return (if (words.isEmpty()) error else if (field.isEmpty()) words else "$field: $words").take(160)
    }

    data class Result(val config: String, val tag: String)

    /**
     * [config] without its outbound number [index]; null when that is no way out: no such outbound, not a server
     * (a group, direct), the last server of a group, since a start with nothing to go through is no start, or a
     * config where what is left could lead past the VPN ([leadsThroughServers]).
     */
    fun without(config: String, index: Int): Result? {
        val root = runCatching { JSONObject(config) }.getOrNull() ?: return null
        if (!leadsThroughServers(root)) return null
        val outbounds = root.optJSONArray("outbounds") ?: return null
        val failed = outbounds.optJSONObject(index) ?: return null
        val tag = failed.optString("tag")
        if (tag.isEmpty() || failed.optString("type") in NOT_SERVERS) return null
        return remove(root, setOf(tag))?.let { Result(it, tag) }
    }

    /**
     * Whether all that is not sent elsewhere by a rule goes through servers, whichever of them is taken out: the
     * default way out (route.final, else the first outbound, as in the core) is a group, and no group has «direct» or
     * «block» in it. ConfigGenerator's configs are all of this kind. A ready config of another provider need not be:
     * in [server, direct] without a group the core made «direct» the default once the server was gone, and the app
     * said «Connected» while everything went past the VPN with the real address (5.8.6). Such a start ends with the
     * core's error, as it did before.
     */
    private fun leadsThroughServers(root: JSONObject): Boolean {
        val array = root.optJSONArray("outbounds") ?: return false
        val outbounds = (0 until array.length()).mapNotNull { array.optJSONObject(it) }
        val final = root.optJSONObject("route")?.optString("final").orEmpty()
        val default = if (final.isEmpty()) outbounds.firstOrNull() else outbounds.firstOrNull { it.optString("tag") == final }
        if (default == null || default.optString("type") !in GROUPS) return false
        val notServers = outbounds.filter { it.optString("type") in NOT_SERVERS - GROUPS }.map { it.optString("tag") }.toSet()
        return outbounds.filter { it.optString("type") in GROUPS }.none { group ->
            val members = group.optJSONArray("outbounds") ?: JSONArray()
            (0 until members.length()).any { members.optString(it) in notServers }
        }
    }

    private fun remove(root: JSONObject, tags: Set<String>): String? {
        val outbounds = root.optJSONArray("outbounds") ?: return null
        val kept = JSONArray()
        var removed = 0
        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(i) ?: continue
            if (outbound.optString("tag") in tags && outbound.optString("type") !in NOT_SERVERS) {
                removed++
                continue
            }
            if (outbound.optString("type") in GROUPS) {
                val members = outbound.optJSONArray("outbounds") ?: JSONArray()
                val left = JSONArray()
                for (j in 0 until members.length()) members.optString(j).takeIf { it !in tags }?.let { left.put(it) }
                if (members.length() > 0 && left.length() == 0) return null
                outbound.put("outbounds", left)
                if (outbound.optString("default") in tags) outbound.remove("default")
            }
            kept.put(outbound)
        }
        if (removed == 0) return root.toString()
        root.put("outbounds", kept)
        return root.toString()
    }
}
