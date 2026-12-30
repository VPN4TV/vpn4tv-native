package com.vpn4tv.app.converter

import com.vpn4tv.app.lan.LanImportServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream

/**
 * A key page of VPN Generator and its clones ([KeyPage]): a link that holds the key in itself, pasted past the bot. The cases are
 * those of the server's own reading (test/key-page.test.js there). Every key, host and password below is made up.
 */
class KeyPageTest {
    private val id = "11111111-2222-4333-8444-555555555555"
    private val main = JSONObject().put("id", id).put("port", 443).put("address", "a.example").put("shortId", "0011aabb")
        .put("publicKey", "PBK_example_000000000000000000000000000000").put("serverName", "www.example.com")
    private val ss = JSONObject().put("host", "a.example").put("port", 24203).put("cipher", "chacha20-ietf-poly1305")
        .put("password", "p".repeat(20)).put("outline", JSONObject().put("prefix", "HTTP/1.1 "))
    private val named = JSONObject().put("name", "VPN_99_1700000000").put("domain", "k.example").put("version", 1)
    private val sub = "https://sub.example/s/AbCd"

    private fun key(vararg parts: Pair<String, Any?>) = JSONObject().put("config", named).apply { parts.forEach { put(it.first, it.second) } }
    private val whole = key("protocol0" to main, "shadowsocks" to ss, "subscription" to JSONArray().put(sub))

    private fun pack(json: JSONObject, gzip: Boolean = true): String {
        val out = ByteArrayOutputStream()
        (if (gzip) GZIPOutputStream(out) else DeflaterOutputStream(out)).use { it.write(json.toString().toByteArray()) }
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var n = BigInteger(1, out.toByteArray())
        val text = StringBuilder()
        while (n.signum() > 0) { val (q, r) = n.divideAndRemainder(BigInteger.valueOf(58)); text.append(alphabet[r.toInt()]); n = q }
        return text.reverse().toString()
    }

    private fun answer(body: String, title: String? = null) = SubscriptionResponse(body, title, 12, null, null, null)

    // Links that go through android.net.Uri do not parse in a unit test, these do.
    private val payload =
        "AAEBAQtiZWxsLmE0ZS5hcgULdnBuNHR2LXRlc3QGGGNkNzY1OWFmM2QzM2I3NDllMjIwYTcyOAIQYmVsbC5hNGUuYXI6ODQ0MwwOVlBONFRWIFRUIHRlc3Q"
    private val server = "tt://?${payload}E#EE1"

    @Test
    fun everyFormOfTheLinkIsRead() {
        for (gzip in listOf(true, false)) {
            val data = pack(whole, gzip)
            for (link in listOf(
                "https://s3.example.com/storage/g19n.html?search=$data", "https://s3.example.com/g19n.html?lang=ru&search=$data&x=1",
                "g19://open?search=$data", "g19://$data", "vgc://$data", "https://key.example/vgc://$data", "breakfast://$data",
            )) {
                val page = KeyPage.read(link)
                assertNotNull(link.take(30), page)
                assertEquals(link, page!!.address)
                assertEquals(sub, page.subscription)
                assertEquals(2, page.links.size)
                assertEquals("VPN_99_1700000000", page.name)
                assertEquals(listOf(link), KeyPage.unfold(link))
                assertTrue(HwidService.isAddress(link))
            }
        }
    }

    @Test
    fun theWordsAroundTheLinkAreNotItsAddress() {
        val link = "https://s3.example.com/g19n.html?search=${pack(whole)}"
        for (text in listOf("Вот мой ключ: $link", "$link не работает", "<a href=\"$link\">ключ</a>", "ключ\t$link\tздесь")) {
            assertEquals(link, KeyPage.read(text)!!.address)
        }
    }

    @Test
    fun theServersOfThePageBecomeLinks() {
        val links = KeyPage.read("vgc://" + pack(whole))!!.links
        assertEquals(
            "vless://$id@a.example:443?security=reality&encryption=none&headerType=none&fp=chrome&type=tcp&flow=xtls-rprx-vision" +
                "&pbk=PBK_example_000000000000000000000000000000&sni=www.example.com&sid=0011aabb#VPN_99_1700000000",
            links[0],
        )
        // chacha20-ietf-poly1305:pppppppppppppppppppp
        assertEquals("ss://Y2hhY2hhMjAtaWV0Zi1wb2x5MTMwNTpwcHBwcHBwcHBwcHBwcHBwcHBwcA==@a.example:24203?prefix=HTTP%2F1.1%20#VPN_99_1700000000%20SS", links[1])
    }

    @Test
    fun severalMainServersComeByPriorityWithoutTheSpareOnes() {
        fun at(host: String, priority: Int?, spare: Boolean = false) =
            JSONObject(main.toString()).put("address", host).apply { priority?.let { put("priority", it) }; if (spare) put("fallback", true) }
        val page = KeyPage.read("vgc://" + pack(key("protocol0" to JSONArray().put(at("c.example", 3)).put(at("f.example", null, true)).put(at("b.example", 1)))))!!
        assertNull(page.subscription)
        assertEquals(listOf("b.example" to "VPN_99_1700000000", "c.example" to "VPN_99_1700000000%202"), page.links.map { it.substringAfter('@').substringBefore(':') to it.substringAfter('#') })
        // Without a subscription there is nothing to renew: the servers themselves are added, not an address.
        assertEquals(page.links, KeyPage.unfold(page.address))
    }

    @Test
    fun amneziaWgIsWrittenInTheWordsOfOurLinks() {
        val own = JSONObject().put("Address", "10.8.0.2/32, fd00::2/128").put("PrivateKey", "cHJpdmF0ZQ+/=").put("Jc", 4).put("Jmin", 40).put("Jmax", 70)
            .put("S1", 10).put("S2", 20).put("H1", 1).put("H2", 2).put("H3", 3).put("H4", 4)
        val peer = JSONObject().put("Endpoint", "w.example:51820").put("PublicKey", "cHVibGlj").put("PresharedKey", "c2hhcmVk")
        val link = KeyPage.read("vgc://" + pack(key("wireguard" to JSONObject().put("Interface", own).put("Peer", peer))))!!.links.single()
        assertEquals(
            "wg://w.example:51820?local_address=10.8.0.2%2F32%2Cfd00%3A%3A2%2F128&private_key=cHJpdmF0ZQ%2B%2F%3D&peer_public_key=cHVibGlj" +
                "&server=w.example&server_port=51820&pre_shared_key=c2hhcmVk&awg_jc=4&fake_packets=40-70&fake_packets_size=10-20" +
                "&awg_h1=1&awg_h2=2&awg_h3=3&awg_h4=4#VPN_99_1700000000%20AWG",
            link,
        )
        // A plain WireGuard is left out: nothing usable is left of this page.
        listOf("Jc", "Jmin", "Jmax", "S1", "S2", "H1", "H2", "H3", "H4").forEach(own::remove)
        val plain = KeyPage.read("vgc://" + pack(key("wireguard" to JSONObject().put("Interface", own).put("Peer", peer))))!!
        assertTrue(plain.links.isEmpty())
    }

    @Test
    fun everythingElseIsReadAsBefore() {
        val none = listOf(
            "https://sub.example.com/api/v1/client?token=abcdef", "https://sub.example.com/s/x?search=" + "A".repeat(80), "ssconf://k.example/x",
            "vless://$id@a.example:443?type=tcp#A", "https://api.vpn4tv.com/configs/1/abc", "как подключить телевизор?", "", server,
            // Unpacks, and is no key.
            "https://x.example/p?search=" + pack(JSONObject().put("hello", "мир".repeat(20))),
            "https://x.example/p?search=" + "z".repeat(9000),
        )
        for (text in none) {
            assertNull(text.take(40), KeyPage.read(text))
            assertEquals(listOf(text), KeyPage.unfold(text))
        }
        assertFalse(HwidService.isAddress(server))
        assertTrue(HwidService.isAddress(none[0]))
    }

    @Test(timeout = 5000)
    fun aSmallLinkThatUnpacksToMegabytesIsRefused() {
        val bomb = pack(key("protocol0" to main, "x" to "a".repeat(3_000_000)))
        assertTrue(bomb.length < 8000)
        assertNull(KeyPage.read("https://x.example/p?search=$bomb"))
    }

    @Test
    fun serversThatCannotStandInALinkAreLeftOut() {
        for (host in listOf("a.example/x", "u@a.example", "a.example?x=1", "a b", "")) {
            assertTrue(host, KeyPage.read("vgc://" + pack(key("protocol0" to JSONObject(main.toString()).put("address", host))))!!.links.isEmpty())
        }
        assertTrue(KeyPage.read("vgc://" + pack(key("protocol0" to JSONObject(main.toString()).put("port", 70000))))!!.links.isEmpty())
        val v6 = KeyPage.read("vgc://" + pack(key("protocol0" to JSONObject(main.toString()).put("address", "2001:db8::1"))))!!
        assertTrue(v6.links.single().startsWith("vless://$id@[2001:db8::1]:443?"))
    }

    @Test
    fun aDownloadPutsTheServersOfThePageAfterTheSubscription() {
        val page = KeyPage.read("vgc://" + pack(whole))!!
        for (adding in listOf(true, false)) {
            val asked = ArrayList<String>()
            val got = HwidService.throughPage(page, adding) { asked += it; answer("$server\n", "OTTER") }
            assertEquals(listOf(sub), asked)
            assertEquals(listOf(server) + page.links, got.body.lines())
            assertEquals("OTTER", got.title)
            assertEquals(12, got.updateIntervalHours)
        }
    }

    @Test
    fun aSubscriptionThatIsAWholeConfigStaysAsItIs() {
        val page = KeyPage.read("vgc://" + pack(whole))!!
        val config = """{"inbounds":[{"type":"tun"}],"outbounds":[{"type":"direct","tag":"direct"}]}"""
        assertEquals(1, ProxyParser.parseSubscription(config).size)
        for (adding in listOf(true, false)) assertEquals(config, HwidService.throughPage(page, adding) { answer(config) }.body)
    }

    @Test
    fun aSubscriptionWithoutANameTakesThePagesOnlyWhenItIsAdded() {
        val page = KeyPage.read("vgc://" + pack(whole))!!
        assertEquals("VPN_99_1700000000", HwidService.throughPage(page, true) { answer(server) }.title)
        // A refresh renames the key after the title: the user's own name for it stays.
        assertNull(HwidService.throughPage(page, false) { answer(server) }.title)
    }

    @Test
    fun aSilentSubscriptionLeavesThePagesServersOnlyToANewKey() {
        val page = KeyPage.read("vgc://" + pack(whole))!!
        for (bad in listOf<(String) -> SubscriptionResponse>(
            { throw IOException("no answer") }, { throw HwidService.ServerAnswered("HTTP 502", 502) }, { answer("<!DOCTYPE html><html></html>") }, { answer("") },
        )) assertEquals(page.links, HwidService.throughPage(page, adding = true, download = bad).body.lines())

        // At a refresh the servers of the subscription would go out of the key: it fails, and the files stay.
        assertTrue(runCatching { HwidService.throughPage(page, false) { throw IOException("no answer") } }.exceptionOrNull() is IOException)
        assertEquals("<html></html>", HwidService.throughPage(page, false) { answer("<html></html>") }.body)

        // Nothing but a subscription in the page: its failure is the answer.
        val only = KeyPage.read("vgc://" + pack(key("subscription" to JSONArray().put(sub))))!!
        assertTrue(runCatching { HwidService.throughPage(only, true) { throw IOException("no answer") } }.exceptionOrNull() is IOException)
    }

    @Test
    fun theAddressOfThePageForThePhoneIsNoKey() {
        for (own in listOf("http://192.168.1.5:41235/a7k2", "http://10.142.33.83:5021/zz9q/")) assertTrue(own, LanImportServer.isPageAddress(own))
        for (other in listOf(
            "http://192.168.1.5:2096/sub/abcdef", "https://192.168.1.5:41235/a7k2", "http://sub.example.com/a7k2", "http://203.0.113.7:8080/sub", server,
        )) assertFalse(other, LanImportServer.isPageAddress(other))
    }
}
