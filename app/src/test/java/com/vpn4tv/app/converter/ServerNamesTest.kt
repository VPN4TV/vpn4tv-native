package com.vpn4tv.app.converter

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** The names in a server's settings as DNS and TLS take them ([ProxyParser.asciiHost]). */
class ServerNamesTest {
    // A seller's mark behind «.ru», as in report L6MX28: zero-width space and joiners, here with every one of the kind.
    private val mark = "\u200d\u200b\u200c\u200c\u200b\u2060\ufeff\u200d"

    @Test
    fun charactersNobodySeesAreNoPartOfAName() {
        assertEquals("cdn.example.ru", ProxyParser.asciiHost("cdn.example.ru$mark"))
        assertEquals("cdn.example.ru", ProxyParser.asciiHost("${mark}cdn.\u200bexample.ru\u00ad "))
        assertEquals("192.0.2.1", ProxyParser.asciiHost("192.0.2.1$mark"))
    }

    @Test
    fun aNationalNameGoesInItsXnForm() {
        assertEquals("xn--e1afmkfd.xn--p1ai", ProxyParser.asciiHost("пример.рф"))
        assertEquals("cdn.xn--e1afmkfd.xn--p1ai", ProxyParser.asciiHost("cdn.ПРИМЕР.рф$mark"))
    }

    @Test
    fun aPlainNameComesBackAsItIs() {
        for (name in listOf("", "example.com", "Example.COM", "192.0.2.1", "2001:db8::1", "[2001:db8::1]", "a.example,b.example", "*.example.com")) {
            assertSame(name, ProxyParser.asciiHost(name))
        }
    }

    @Test
    fun everyNameOfACoreServerIsCleanedAndItsTitleIsNot() {
        // A family emoji is held together by the same zero-width joiner.
        val title = "\uD83D\uDC68\u200d\uD83D\uDC69\u200d\uD83D\uDC67 Дом"
        val proxy = ProxyParser.plainNames(ProxyConfig(title, "vless", "ws.example.ru$mark", 443, JSONObject()
            .put("type", "vless").put("tag", title).put("server", "ws.example.ru$mark").put("server_port", 443)
            .put("tls", JSONObject().put("enabled", true).put("server_name", "sni.example.ru$mark"))
            .put("transport", JSONObject().put("type", "ws").put("path", "/п").put("headers", JSONObject().put("Host", "host.example.ru$mark"))
                .put("host", JSONArray(listOf("a.example.ru$mark", "b.example.ru"))))))
        assertEquals(title, proxy.tag)
        assertEquals(title, proxy.outbound.getString("tag"))
        assertEquals("ws.example.ru", proxy.server)
        assertEquals("ws.example.ru", proxy.outbound.getString("server"))
        assertEquals("sni.example.ru", proxy.outbound.getJSONObject("tls").getString("server_name"))
        val transport = proxy.outbound.getJSONObject("transport")
        assertEquals("host.example.ru", transport.getJSONObject("headers").getString("Host"))
        assertEquals(listOf("a.example.ru", "b.example.ru"), transport.getJSONArray("host").let { h -> (0 until h.length()).map(h::getString) })
        assertEquals("a path is the server's own matter", "/п", transport.getString("path"))
    }

    @Test
    fun soIsEveryNameOfAnXrayServer() {
        val proxy = ProxyParser.plainNames(ProxyConfig("X", "vless", "xh.example.ru$mark", 443, JSONObject(), xrayOutbound = JSONObject()
            .put("tag", "X").put("protocol", "vless")
            .put("settings", JSONObject().put("vnext", JSONArray().put(JSONObject().put("address", "xh.example.ru$mark").put("port", 443))))
            .put("streamSettings", JSONObject().put("network", "xhttp")
                .put("tlsSettings", JSONObject().put("serverName", "sni.example.ru$mark"))
                .put("xhttpSettings", JSONObject().put("host", "host.example.ru$mark").put("path", "/x")
                    .put("extra", JSONObject().put("downloadSettings", JSONObject().put("address", "down.example.ru$mark")))))))
        val xray = proxy.xrayOutbound!!
        assertEquals("xh.example.ru", proxy.server)
        assertEquals("xh.example.ru", xray.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getString("address"))
        val stream = xray.getJSONObject("streamSettings")
        assertEquals("sni.example.ru", stream.getJSONObject("tlsSettings").getString("serverName"))
        val xhttp = stream.getJSONObject("xhttpSettings")
        assertEquals("host.example.ru", xhttp.getString("host"))
        assertEquals("down.example.ru", xhttp.getJSONObject("extra").getJSONObject("downloadSettings").getString("address"))
    }

    @Test
    fun theBridgesThatReadTextGetTheCleanNameToo() {
        val awg = ProxyParser.plainNames(ProxyConfig("W", "wireguard", "wg.example.ru$mark", 51820, JSONObject(),
            awgIni = "[Peer]\nEndpoint = wg.example.ru$mark:51820\n"))
        assertEquals("[Peer]\nEndpoint = wg.example.ru:51820\n", awg.awgIni)
    }

    @Test
    fun aReadyConfigOfTheCoreIsLeftAlone() {
        // «server» in a DNS rule is the tag of a DNS server there, and a tag may be in any language.
        val config = JSONObject().put("dns", JSONObject().put("rules", JSONArray().put(JSONObject().put("server", "днс"))))
        val proxy = ProxyConfig("_singbox_passthrough_", "singbox", "", 0, config)
        assertSame(proxy, ProxyParser.plainNames(proxy))
        assertEquals("днс", config.getJSONObject("dns").getJSONArray("rules").getJSONObject(0).getString("server"))
    }

    @Test
    fun aSubscriptionGoesThroughIt() {
        val key = JSONObject().put("outbounds", JSONArray().put(JSONObject().put("tag", "S").put("protocol", "trojan").put("settings",
            JSONObject().put("servers", JSONArray().put(JSONObject().put("address", "tr.example.ru$mark").put("port", 443).put("password", "p"))))))
        val proxy = ProxyParser.parseSubscription(key.toString()).single()
        assertEquals("tr.example.ru", proxy.server)
        assertEquals("tr.example.ru", proxy.outbound.getString("server"))
    }
}
