package com.vpn4tv.app.bg

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * What a profile has besides the servers of its bridges that did not start.
 *
 * A bridge none of whose servers can start ended the start of the VPN, though the key had servers of other kinds. Now
 * the VPN starts without that bridge: nobody listens on its ports, and the core takes its servers for dead. (One bad
 * server among good ones is left out inside the bridge.) The desktop has the same rule in its core.
 */
object BridgeServers {
    /** The outbounds a person does not choose as a server. */
    private val NOT_SERVERS = setOf("", "direct", "block", "dns", "selector", "urltest")

    /**
     * True when [profile], the core's config, has a server that goes through none of the bridges [failed];
     * [sidecars] are the configs of the bridges by kind.
     */
    fun othersLeft(profile: String, sidecars: Map<String, String?>, failed: Set<String>): Boolean {
        val deadPorts = failed.flatMap { ports(sidecars[it]) }.toSet()
        val root = json(profile) ?: return false
        return (objects(root.optJSONArray("outbounds")) + objects(root.optJSONArray("endpoints"))).any { outbound ->
            outbound.optString("type") !in NOT_SERVERS &&
                !(isLoopback(outbound.optString("server")) && outbound.optInt("server_port") in deadPorts)
        }
    }

    /** The xhttp bridge names its ports in inbounds, the others in endpoints. */
    private fun ports(sidecar: String?): List<Int> {
        val root = sidecar?.let(::json) ?: return emptyList()
        return (objects(root.optJSONArray("inbounds")) + objects(root.optJSONArray("endpoints")))
            .map { it.optInt("port") }.filter { it > 0 }
    }

    private fun isLoopback(server: String) = server.startsWith("127.") || server == "::1"

    private fun objects(array: JSONArray?): List<JSONObject> =
        if (array == null) emptyList() else (0 until array.length()).mapNotNull { array.optJSONObject(it) }

    private fun json(text: String): JSONObject? = try {
        JSONObject(text)
    } catch (_: JSONException) {
        null
    }
}
