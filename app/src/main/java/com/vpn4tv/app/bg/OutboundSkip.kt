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

    private val INDEX = Regex("""initialize outbound\[(\d+)]""")
    private val GROUPS = setOf("selector", "urltest")
    private val NOT_SERVERS = GROUPS + setOf("direct", "block", "dns")

    /** Which outbound of the config the core could not set up, by its error; null for any other error. */
    fun failedIndex(error: String?): Int? = error?.let { INDEX.find(it)?.groupValues?.get(1)?.toIntOrNull() }

    /** The core's own words after «initialize outbound[N]: », for a note. */
    fun reason(error: String?): String = error?.substringAfter("]: ", error).orEmpty().take(160)

    data class Result(val config: String, val tag: String)

    /**
     * [config] without its outbound number [index]; null when that is no way out: no such outbound, not a server
     * (a group, direct), or the last server of a group, since a start with nothing to go through is no start.
     */
    fun without(config: String, index: Int): Result? {
        val root = runCatching { JSONObject(config) }.getOrNull() ?: return null
        val outbounds = root.optJSONArray("outbounds") ?: return null
        val failed = outbounds.optJSONObject(index) ?: return null
        val tag = failed.optString("tag")
        if (tag.isEmpty() || failed.optString("type") in NOT_SERVERS) return null
        return remove(root, setOf(tag))?.let { Result(it, tag) }
    }

    /** [config] without the servers tagged [tags], left out earlier in this session; as it is when that cannot be done. */
    fun withoutTags(config: String, tags: Set<String>): String {
        if (tags.isEmpty()) return config
        val root = runCatching { JSONObject(config) }.getOrNull() ?: return config
        return remove(root, tags) ?: config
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
