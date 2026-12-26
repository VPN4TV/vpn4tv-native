package com.vpn4tv.app.converter

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RealityKeyFilterTest {
    // 32 bytes in URL-safe base64 without padding: 43 characters.
    private val key = "Xj9-3kQw7Z_aB1cD2eF3gH4iJ5kL6mN7oP8qR9sT0uV"

    // android.net.Uri is a stub on the JVM, so a vless link cannot be parsed here: the servers are built as the
    // parser builds them, and the filter is the one parse() and parseSubscription() apply.
    private fun server(tag: String, pbk: String, sid: String = "0123abcd") = ProxyConfig(
        tag = tag, type = "vless", server = "192.0.2.10", serverPort = 443,
        outbound = JSONObject().put("type", "vless").put("tag", tag).put("tls", JSONObject().put("enabled", true)
            .put("reality", JSONObject().put("enabled", true).put("public_key", pbk).put("short_id", sid))),
    )

    @Test
    fun `a key of 32 bytes with a hex short id is taken`() {
        assertEquals(43, key.length)
        assertTrue(ProxyParser.usableRealityKey(key, "0123abcd"))
        assertTrue(ProxyParser.usableRealityKey(key, ""))
        assertTrue(ProxyParser.usableRealityKey(key, "0123456789ABCDEF"))
    }

    @Test
    fun `what the core refuses is not taken`() {
        assertFalse("empty: the entry of report 3UAWQN", ProxyParser.usableRealityKey("", ""))
        assertFalse("too short", ProxyParser.usableRealityKey(key.dropLast(1), ""))
        assertFalse("too long", ProxyParser.usableRealityKey(key + "A", ""))
        assertFalse("padded", ProxyParser.usableRealityKey(key.dropLast(1) + "=", ""))
        assertFalse("standard alphabet", ProxyParser.usableRealityKey(key.replace('-', '+'), ""))
        assertFalse("odd short id", ProxyParser.usableRealityKey(key, "abc"))
        assertFalse("not hex", ProxyParser.usableRealityKey(key, "zz"))
        assertFalse("nine bytes: the core has room for eight", ProxyParser.usableRealityKey(key, "0123456789abcdef01"))
    }

    @Test
    fun `a server with a wrong key is not kept, one with a right key is`() {
        assertTrue(ProxyParser.usableReality(server("Server", key)))
        assertFalse(ProxyParser.usableReality(server("Empty", "")))
        assertFalse(ProxyParser.usableReality(server("Short", "short")))
        assertFalse(ProxyParser.usableReality(server("LongId", key, sid = "0123456789abcdef01")))
    }

    @Test
    fun `one wrong entry leaves the rest of a subscription`() {
        val servers = listOf(server("Server", key), server("Placeholder", ""), server("Third", key))
        assertEquals(listOf("Server", "Third"), servers.filter { ProxyParser.usableReality(it) }.map { it.tag })
    }

    @Test
    fun `a server without REALITY is not looked at`() {
        val plain = ProxyConfig("P", "vless", "192.0.2.1", 443, JSONObject().put("type", "vless").put("tag", "P"))
        assertTrue(ProxyParser.usableReality(plain))
        val bridged = plain.copy(xrayOutbound = JSONObject().put("streamSettings",
            JSONObject().put("security", "reality").put("realitySettings", JSONObject().put("publicKey", "").put("shortId", ""))))
        assertFalse(ProxyParser.usableReality(bridged))
    }
}
