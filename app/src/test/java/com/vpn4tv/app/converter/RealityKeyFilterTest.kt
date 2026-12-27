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

    // Xray's REALITY settings as another provider's config writes them.
    private fun realitySettings(vararg keys: Pair<String, Any?>) = JSONObject().put("serverName", "example.com")
        .put("fingerprint", "chrome").put("shortId", "ab12").apply { keys.forEach { (name, value) -> put(name, value ?: JSONObject.NULL) } }

    private fun bridged(settings: JSONObject) = ProxyConfig("X", "vless", "192.0.2.1", 443, JSONObject(),
        xrayOutbound = JSONObject().put("streamSettings", JSONObject().put("network", "xhttp").put("security", "reality")
            .put("realitySettings", settings)))

    @Test
    fun `an xhttp server whose key is written under Xray's newer name stays`() {
        // 5.8.6 knew «publicKey» only and dropped such servers, which had worked in 5.8.5.
        assertTrue(ProxyParser.usableReality(bridged(realitySettings("password" to key))))
        assertTrue(ProxyParser.usableReality(bridged(realitySettings("publicKey" to key))))
        assertTrue(ProxyParser.usableReality(bridged(realitySettings("publicKey" to key, "password" to ""))))
        assertTrue(ProxyParser.usableReality(bridged(realitySettings("publicKey" to key, "password" to null))))
        assertFalse("neither name", ProxyParser.usableReality(bridged(realitySettings())))
        assertFalse("the name that wins has no key", ProxyParser.usableReality(bridged(realitySettings("publicKey" to key, "password" to "short"))))
    }

    @Test
    fun `a server the core dials itself gets its key from either name`() {
        fun publicKey(settings: JSONObject): String? {
            val outbound = JSONObject().put("tag", "S").put("protocol", "vless")
                .put("settings", JSONObject().put("vnext", org.json.JSONArray().put(JSONObject().put("address", "192.0.2.10").put("port", 443)
                    .put("users", org.json.JSONArray().put(JSONObject().put("id", "11111111-2222-3333-4444-555555555555"))))))
                .put("streamSettings", JSONObject().put("network", "tcp").put("security", "reality").put("realitySettings", settings))
            return ProxyParser.parseSubscription(JSONObject().put("outbounds", org.json.JSONArray().put(outbound)).toString())
                .singleOrNull()?.outbound?.getJSONObject("tls")?.getJSONObject("reality")?.getString("public_key")
        }
        val other = "A" + key.drop(1)
        assertEquals(key, publicKey(realitySettings("password" to key)))
        assertEquals(key, publicKey(realitySettings("publicKey" to key)))
        assertEquals("password wins, as in Xray", key, publicKey(realitySettings("publicKey" to other, "password" to key)))
        assertEquals(null, publicKey(realitySettings()))
    }

    @Test
    fun `an empty short id may be written as null, as Xray takes it`() {
        assertTrue(ProxyParser.usableReality(bridged(realitySettings("publicKey" to key, "shortId" to null))))
    }

    @Test
    fun `REALITY without settings is refused by Xray, however the word is written`() {
        val stream = JSONObject().put("network", "xhttp").put("security", "reality")
        fun over(stream: JSONObject) = ProxyConfig("X", "vless", "192.0.2.1", 443, JSONObject(), xrayOutbound = JSONObject().put("streamSettings", stream))
        assertFalse(ProxyParser.usableReality(over(stream)))
        assertFalse(ProxyParser.usableReality(over(JSONObject(stream.toString()).put("security", "Reality").put("realitySettings", realitySettings("publicKey" to "")))))
        assertTrue(ProxyParser.usableReality(over(JSONObject(stream.toString()).put("security", "tls"))))
    }
}
