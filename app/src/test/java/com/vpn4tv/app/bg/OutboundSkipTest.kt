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
    fun `a reload starts without the servers left out before, and with all of them when none was`() {
        val c = config("A", "B", "C")
        assertEquals(c, OutboundSkip.withoutTags(c, emptySet()))
        assertEquals(listOf("auto", "select", "A", "direct"), tags(OutboundSkip.withoutTags(c, setOf("B", "C"))))
        // A key that changed and no longer has the server is left as it is.
        assertEquals(listOf("auto", "select", "A", "B", "C", "direct"), tags(OutboundSkip.withoutTags(c, setOf("Z"))))
        // Leaving out every server is not done: the config comes back whole, and the core says what is wrong.
        assertEquals(c, OutboundSkip.withoutTags(c, setOf("A", "B", "C")))
    }
}
