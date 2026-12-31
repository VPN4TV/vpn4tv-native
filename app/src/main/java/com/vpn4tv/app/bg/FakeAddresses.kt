package com.vpn4tv.app.bg

import org.json.JSONArray
import org.json.JSONObject

/**
 * The made-up addresses of FakeDNS outlive the config that gave them out: Android's DNS cache keeps an answer for ten
 * minutes, apps keep it longer. After a reload to a config without FakeDNS (the setting switched off, a key made only
 * of bridges chosen) every such name was dead until it was asked anew, wherever Android keeps the VPN's network across
 * the reload (14 does, 9 does not): the connection to 198.18.0.14 went on to a server that knows no such address.
 *
 * So a config that follows one with FakeDNS keeps its «fakeip» server, without a rule that would ask it: the core
 * still turns an address given out before into its name, which cache.db remembers. Nothing else changes. The server is
 * taken over as it was: with other ranges the core forgets the names.
 */
internal object FakeAddresses {
    /** How long after the last config with FakeDNS the next one keeps the server. */
    const val KEPT_MS = 60 * 60 * 1000L

    private var server: String? = null // of the config that gave addresses out last
    private var givingOut = false // that config is the one the core runs, or ran last
    private var lastGivenOut = 0L

    /** [config] as the core is to get it now; [now] in milliseconds of the time since boot. */
    @Synchronized
    fun forStart(config: String, now: Long = android.os.SystemClock.elapsedRealtime()): String {
        if (givingOut) lastGivenOut = now
        val asked = serverAsked(config)
        givingOut = asked != null
        if (asked != null) {
            server = asked.toString()
            return config
        }
        val known = server ?: return config
        return if (now - lastGivenOut > KEPT_MS) config else keepKnown(config, JSONObject(known))
    }

    /** The «fakeip» server the config's rules send questions to, or null: the config gives no made-up addresses out. */
    fun serverAsked(config: String): JSONObject? {
        val dns = JSONObject(config).optJSONObject("dns") ?: return null
        val asked = dns.optJSONArray("rules").objects().map { it.optString("server") }.toSet()
        return dns.optJSONArray("servers").objects().firstOrNull { it.optString("type") == "fakeip" && it.optString("tag") in asked }
    }

    /** [config] with [known] and the file it reads. Only a config of ours with a tunnel; another's stays as it is. */
    private fun keepKnown(config: String, known: JSONObject): String {
        val root = JSONObject(config)
        val servers = root.optJSONObject("dns")?.optJSONArray("servers") ?: return config
        if (servers.objects().none { it.optString("tag") == "dns-remote" }) return config
        if (servers.objects().any { it.optString("type") == "fakeip" || it.optString("tag") == known.optString("tag") }) return config
        if (root.optJSONArray("inbounds").objects().none { it.optString("type") == "tun" }) return config
        servers.put(known)
        val experimental = root.optJSONObject("experimental") ?: JSONObject().also { root.put("experimental", it) }
        val cache = experimental.optJSONObject("cache_file") ?: JSONObject().also { experimental.put("cache_file", it) }
        cache.put("enabled", true).put("store_fakeip", true)
        return root.toString()
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    /** For tests: as in a new process. */
    @Synchronized
    fun forget() {
        server = null
        givingOut = false
        lastGivenOut = 0L
    }
}
