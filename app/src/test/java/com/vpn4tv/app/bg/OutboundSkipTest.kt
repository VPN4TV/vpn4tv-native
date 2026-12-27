package com.vpn4tv.app.bg

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboundSkipTest {
    private fun config(vararg servers: String, default: String? = null): String {
        val members = JSONArray(servers.toList())
        val outbounds = JSONArray()
            .put(JSONObject().put("type", "urltest").put("tag", "auto").put("outbounds", JSONArray(servers.toList())))
            .put(JSONObject().put("type", "selector").put("tag", "select").put("outbounds", JSONArray(listOf("auto") + servers.toList()))
                .apply { if (default != null) put("default", default) })
        for (s in servers) outbounds.put(JSONObject().put("type", "vless").put("tag", s).put("server", "192.0.2.1"))
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        return JSONObject().put("outbounds", outbounds).put("route", JSONObject().put("final", "select")).toString().also { members.length() }
    }

    private fun tags(config: String): List<String> =
        JSONObject(config).getJSONArray("outbounds").let { o -> (0 until o.length()).map { o.getJSONObject(it).getString("tag") } }

    private fun members(config: String, group: String): List<String> =
        JSONObject(config).getJSONArray("outbounds").let { o -> (0 until o.length()).map { o.getJSONObject(it) } }
            .first { it.getString("tag") == group }.getJSONArray("outbounds").let { m -> (0 until m.length()).map { m.getString(it) } }

    @Test
    fun `the core's error names the outbound by its number`() {
        assertEquals(3, OutboundSkip.failedIndex("create service: initialize outbound[3]: invalid public_key"))
        assertEquals(12, OutboundSkip.failedIndex("initialize outbound[12]: decode short_id: encoding/hex: odd length hex string"))
        assertNull(OutboundSkip.failedIndex("start service: start inbound/tun[tun-in]: permission denied"))
        assertNull(OutboundSkip.failedIndex(null))
        assertEquals("invalid public_key", OutboundSkip.reason("create service: initialize outbound[3]: invalid public_key"))
    }

    @Test
    fun `the second server of the report 3UAWQN goes, with its places in both groups`() {
        // outbounds: 0 auto, 1 select, 2 first server, 3 second server, as ConfigGenerator lays them out.
        val before = config("A", "B", "C")
        val result = OutboundSkip.without(before, 3)!!
        assertEquals("B", result.tag)
        assertEquals(listOf("auto", "select", "A", "C", "direct"), tags(result.config))
        assertEquals(listOf("A", "C"), members(result.config, "auto"))
        assertEquals(listOf("auto", "A", "C"), members(result.config, "select"))
    }

    @Test
    fun `a group, direct or a number past the end is not left out`() {
        val c = config("A", "B")
        assertNull(OutboundSkip.without(c, 0))
        assertNull(OutboundSkip.without(c, 1))
        assertNull(OutboundSkip.without(c, 4))
        assertNull(OutboundSkip.without(c, 9))
        assertNull(OutboundSkip.without("not json", 2))
    }

    @Test
    fun `the last server stays, a start with nothing to go through is no start`() {
        assertNull(OutboundSkip.without(config("A"), 2))
    }

    @Test
    fun `the chosen default goes with its server`() {
        val result = OutboundSkip.without(config("A", "B", default = "B"), 3)!!
        val select = JSONObject(result.config).getJSONArray("outbounds").getJSONObject(1)
        assertFalse(select.has("default"))
        assertTrue(JSONObject(OutboundSkip.without(config("A", "B", default = "A"), 3)!!.config)
            .getJSONArray("outbounds").getJSONObject(1).getString("default") == "A")
    }

    @Test
    fun `a refusal at the reading stage names the server too`() {
        // The words of the core itself, taken from a running client on 2026-12-27.
        val transport = "decode config: outbounds[3].transport: unknown transport type: xhttp"
        assertEquals(3, OutboundSkip.failedIndex(transport))
        assertEquals("transport: unknown transport type: xhttp", OutboundSkip.reason(transport))
        assertEquals("unknown outbound type: nosuchtype", OutboundSkip.reason("decode config: outbounds[12]: unknown outbound type: nosuchtype"))
        assertEquals(3, OutboundSkip.failedIndex("decode config: outbounds[3].server_port: json: cannot unmarshal number 70000 into Go struct field"))
        assertNull(OutboundSkip.failedIndex("decode config: duplicate outbound/endpoint tag: auto"))
        assertNull(OutboundSkip.failedIndex("decode config: inbounds[0].address: bad"))
        assertEquals("another error", OutboundSkip.reason("another error"))
        assertEquals("", OutboundSkip.reason(null))
    }

    @Test
    fun `servers go one by one, the numbers follow the shortened config`() {
        val first = OutboundSkip.without(config("A", "B", "C", "D"), 3)!!
        val second = OutboundSkip.without(first.config, 3)!!
        assertEquals(listOf("B", "C"), listOf(first.tag, second.tag))
        assertEquals(listOf("auto", "select", "A", "D", "direct"), tags(second.config))
    }

    private fun ready(vararg outbounds: JSONObject, final: String? = null): String = JSONObject()
        .put("outbounds", JSONArray(outbounds.toList()))
        .put("route", JSONObject().apply { if (final != null) put("final", final) }).toString()

    private fun server(tag: String) = JSONObject().put("type", "vless").put("tag", tag).put("server", "192.0.2.1")
    private val direct get() = JSONObject().put("type", "direct").put("tag", "direct")
    private fun selector(tag: String, vararg members: String) =
        JSONObject().put("type", "selector").put("tag", tag).put("outbounds", JSONArray(members.toList()))

    @Test
    fun `a ready config is not cut down to the direct way out`() {
        // sing-box's own example: the server first, then direct, no route.final. Without the server the core makes
        // «direct» the default, and «Connected» would mean everything past the VPN (5.8.6).
        assertNull(OutboundSkip.without(ready(server("proxy"), direct), 0))
        assertNull("another server further down does not become the default",
            OutboundSkip.without(ready(server("proxy"), direct, server("spare")), 0))
        assertNull(OutboundSkip.without(ready(server("proxy"), direct, final = "proxy"), 0))
        assertNull("direct inside the group", OutboundSkip.without(ready(selector("select", "proxy", "direct"), server("proxy"), direct, final = "select"), 1))
        assertNull("direct inside another group", OutboundSkip.without(
            ready(selector("select", "A", "B"), selector("sites", "select", "direct"), server("A"), server("B"), direct, final = "select"), 2))
        assertNull("a final that is not there", OutboundSkip.without(ready(selector("select", "A", "B"), server("A"), server("B"), final = "nowhere"), 1))
    }

    @Test
    fun `a ready config whose way out is a group of servers goes on without one`() {
        val first = OutboundSkip.without(ready(selector("proxy", "A", "B"), server("A"), server("B"), direct), 1)!!
        assertEquals(listOf("proxy", "B", "direct"), tags(first.config))
        assertEquals(listOf("B"), members(first.config, "proxy"))
        assertNull("the last one stays", OutboundSkip.without(first.config, 1))
    }
}
