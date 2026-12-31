package com.vpn4tv.app.converter

import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.Deflater
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The samples of the server's side, with keys made for them (resources/awg-links/links.json, the same file as in the
 * desktop's tests): a link and the .conf the bridge has to get, "" for a link that is left out.
 */
class AmneziaLinksTest {
    private val samples = JSONArray(javaClass.getResource("/awg-links/links.json")!!.readText())
        .let { array -> (0 until array.length()).map { array.getJSONObject(it) } }
        // Uri, which our own wg:// goes through, is empty in a unit test.
        .filter { !it.getString("uri").startsWith("wg://") }

    /** tt:// needs nothing of Android to be read. */
    private fun other(name: String) = "tt://?AAEBAQtiZWxsLmE0ZS5hcg#$name"

    private fun inis(body: String) = ProxyParser.parseSubscription(body).map { it.awgIni ?: it.tag }

    @Test
    fun `every sample alone, as a line among others and in front of them`() {
        assertTrue(samples.size >= 18)
        for (sample in samples) {
            val name = sample.getString("name")
            val uri = sample.getString("uri")
            val expected = listOf(sample.getString("conf")).filter { it.isNotEmpty() }
            assertEquals(name, expected, inis(uri))
            assertEquals(name, listOf("One") + expected + "Two", inis("${other("One")}\n$uri\n${other("Two")}\n"))
            // A vpn:// line in front used to take the whole subscription.
            assertEquals(name, expected + "One", inis("$uri\n${other("One")}"))
        }
    }

    @Test
    fun `the server is read from the config`() {
        val byName = samples.associate { it.getString("name") to it.getString("uri") }
        val hostname = ProxyParser.parseSubscription(byName.getValue("awg31-hostname")).single()
        assertEquals("wireguard" to "localhost", hostname.type to hostname.server)
        assertEquals("NL AWG 2.0", ProxyParser.parseSubscription(byName.getValue("awg20-h-ranges")).single().tag)
        // The name of the link is the first comment, ahead of one in the file.
        assertTrue(ProxyParser.parseSubscription(byName.getValue("awg31-full")).single().tag.endsWith("Германия AWG 3.1"))
    }

    private fun amneziaVpn(root: JSONObject, length: Int? = null): String {
        val json = root.toString().toByteArray()
        val deflater = Deflater().apply { setInput(json); finish() }
        val buffer = ByteArray(json.size + 100)
        val packed = buffer.copyOf(deflater.deflate(buffer))
        val bytes = ByteBuffer.allocate(4 + packed.size).putInt(length ?: json.size).put(packed).array()
        return "vpn://" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun container(name: String, protocol: String, lastConfig: JSONObject) =
        JSONObject().put("container", name).put(protocol, JSONObject().put("last_config", lastConfig.toString()))

    private val conf = "[Interface]\nPrivateKey = yAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk=\nDNS = \$PRIMARY_DNS, 9.9.9.9\n\n" +
        "[Peer]\nPublicKey = xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=\nEndpoint = 203.0.113.50:55424\n"

    @Test
    fun `vpn of AmneziaVPN - the default container first, plain WireGuard too, a length that is only a hint`() {
        val root = JSONObject()
            .put("containers", JSONArray()
                .put(container("amnezia-awg", "awg", JSONObject().put("config", conf.replace("203.0.113.50", "203.0.113.99"))))
                .put(container("amnezia-wireguard", "wireguard", JSONObject().put("config", conf).put("mtu", 1280))))
            .put("defaultContainer", "amnezia-wireguard")
            .put("description", "Home\nEndpoint = 1.2.3.4:5")
            .put("dns1", "1.1.1.1")
        val parsed = ProxyParser.parseSubscription(amneziaVpn(root, length = 255)).single()
        assertEquals("203.0.113.50", parsed.server)
        assertEquals(
            "# Home Endpoint = 1.2.3.4:5\n" +
                conf.replace("[Interface]\n", "[Interface]\nMTU = 1280\n").replace("\$PRIMARY_DNS", "1.1.1.1"),
            parsed.awgIni,
        )
    }

    @Test
    fun `a long config is unpacked whole, and its own MTU stays`() {
        val long = conf.replace("[Interface]\n", "[Interface]\r\nmtu = 1200\n") + "# " + "x".repeat(40_000) + "\n"
        val root = JSONObject()
            .put("containers", JSONArray().put(container("a", "awg", JSONObject().put("config", long).put("mtu", "1376"))))
            .put("hostName", "h")
        assertEquals("# h\n$long".replace("\$PRIMARY_DNS", com.vpn4tv.app.utils.DnsProviders.udpCandidates[0]), inis(amneziaVpn(root, length = 255)).single())
    }

    @Test
    fun `a link that holds nothing for us is left out`() {
        assertEquals(emptyList<String>(), inis(amneziaVpn(JSONObject().put("containers", JSONArray()))))
        assertEquals(emptyList<String>(), inis("vpn://AAAA"))
        assertEquals(emptyList<String>(), inis("vpn://" + Base64.getUrlEncoder().encodeToString("only text".toByteArray())))
    }
}
