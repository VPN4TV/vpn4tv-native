package com.vpn4tv.app.bg

import com.vpn4tv.app.converter.HwidService
import com.vpn4tv.app.utils.SessionJournal
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Server names for support (ServerNames), the DNS answer words, and the crash guard's mark with the boot time. */
class ServerNamesTest {
    // A config the way BoxService leaves it after injectResolvedHosts: one name pinned, one by IP,
    // one name the chain did not answer (no pin), a WireGuard endpoint's peer, a bridge on the loopback.
    private val config = JSONObject(
        """
        {
          "dns": {"servers": [
            {"type": "https", "tag": "dns-remote", "server": "9.9.9.9", "detour": "select"},
            {"type": "https", "tag": "dns-direct", "server": "9.9.9.9", "path": "/dns-query"},
            {"type": "hosts", "tag": "dns-hosts", "predefined": {"nl1.example.net": ["192.0.2.1", "192.0.2.2"]}}
          ]},
          "outbounds": [
            {"type": "vless", "tag": "NL 1", "server": "nl1.example.net", "domain_resolver": "dns-hosts"},
            {"type": "vless", "tag": "DE 1", "server": "192.0.2.10"},
            {"type": "trojan", "tag": "FI 1", "server": "fi1.example.net"},
            {"type": "socks", "tag": "bridge", "server": "127.0.0.127"},
            {"type": "urltest", "tag": "auto", "outbounds": ["NL 1", "DE 1", "FI 1"]},
            {"type": "direct", "tag": "direct"}
          ],
          "endpoints": [
            {"type": "wireguard", "tag": "WG 1", "peers": [{"address": "wg.example.net", "port": 51820}]}
          ],
          "route": {"default_domain_resolver": {"server": "dns-direct"}}
        }
        """.trimIndent(),
    )

    @Test
    fun serversAreNamesOnlyWithTheirResolver() {
        val servers = ServerNames.servers(config)
        assertEquals(
            listOf(
                ServerNames.Server("nl1.example.net", "NL 1", "dns-hosts"),
                ServerNames.Server("fi1.example.net", "FI 1", "dns-direct"),
                ServerNames.Server("wg.example.net", "WG 1", "dns-direct"),
            ),
            servers,
        )
    }

    @Test
    fun resolverWords() {
        val (nl, fi) = ServerNames.servers(config)
        assertEquals("dns-hosts (2 pinned)", ServerNames.describeResolver(config, nl))
        assertEquals("dns-direct (https 9.9.9.9)", ServerNames.describeResolver(config, fi))
    }

    @Test
    fun startLineNamesWhatWasNotAnsweredNow() {
        val line = ServerNames.startLine(config, mapOf("fi1.example.net" to "no answer; now: 9.9.9.9 no such name"))
        assertEquals(
            "server names: 3; answered now 1; left to the core 2: " +
                "fi1.example.net [FI 1] by dns-direct (https 9.9.9.9) (no answer; now: 9.9.9.9 no such name); " +
                "wg.example.net [WG 1] by dns-direct (https 9.9.9.9)",
            line,
        )
    }

    @Test
    fun startLineForAStoredPin() {
        val line = ServerNames.startLine(config, mapOf("nl1.example.net" to "a stored answer; now: no answer in 2000 ms"))
        assertTrue(line, line.contains("pinned from a stored answer 1: nl1.example.net (a stored answer; now: no answer in 2000 ms)"))
        assertTrue(line, line.contains("answered now 0"))
    }

    @Test
    fun startLineWithAddressesOnly() {
        val ours = JSONObject("""{"outbounds": [{"type": "vless", "tag": "DE", "server": "192.0.2.10"}, {"type": "hysteria2", "tag": "v6", "server": "2001:db8::1"}]}""")
        assertEquals("server names: none, the config gives addresses", ServerNames.startLine(ours, emptyMap()))
    }

    @Test
    fun withoutDefaultResolverTheDefaultServerIsNamed() {
        val bare = JSONObject("""{"outbounds": [{"type": "vless", "tag": "X", "server": "x.example.net"}]}""")
        assertEquals("the default DNS server", ServerNames.servers(bare).single().resolver)
    }

    @Test
    fun answerWords() {
        assertEquals("no such name", HwidService.outcomeOf(3, 0))
        assertEquals("no address", HwidService.outcomeOf(0, 0))
        assertEquals("1 address", HwidService.outcomeOf(0, 1))
        assertEquals("2 addresses", HwidService.outcomeOf(0, 2))
        assertEquals("server failure", HwidService.outcomeOf(2, 0))
        assertEquals("refused", HwidService.outcomeOf(5, 0))
    }

    @Test
    fun chainWordsPutEqualAnswersTogether() {
        val words = HwidService.chainWords(
            listOf(
                HwidService.DohAnswer("9.9.9.9", emptyList(), "no such name"),
                HwidService.DohAnswer("149.112.112.112", emptyList(), "no such name"),
                HwidService.DohAnswer("dns.adguard-dns.com", emptyList(), "no answer (SocketTimeoutException)"),
                HwidService.DohAnswer("8.8.8.8", listOf("192.0.2.1", "192.0.2.2"), "2 addresses"),
            ),
        )
        assertEquals("9.9.9.9, 149.112.112.112: no such name; dns.adguard-dns.com: no answer (SocketTimeoutException); 8.8.8.8: 2 addresses", words)
    }

    @Test
    fun answerCodeFromAMessage() {
        val reply = HwidService.buildDnsQuery("x.example.net")
        reply[2] = 0x81.toByte()
        reply[3] = 0x83.toByte() // RA + NXDOMAIN
        assertEquals(3, HwidService.dnsRcode(reply))
    }

    @Test
    fun nameInAnotherScriptGoesAsAscii() {
        val query = HwidService.buildDnsQuery("пример.рф")
        val ascii = String(query, Charsets.ISO_8859_1)
        assertTrue(ascii.contains("xn--e1afmkfd"))
        assertTrue(ascii.contains("xn--p1ai"))
    }

    @Test
    fun guardMarkCarriesTheBootTime() {
        val mark = RussiaDirectRuntime.markOf("57001:abc", 1_796_201_881_001L)
        assertEquals("57001:abc" to 1_796_201_881_001L, RussiaDirectRuntime.readMark(mark))
        // 5.7.0's mark: the key alone.
        assertEquals("57000:abc" to null, RussiaDirectRuntime.readMark("57000:abc"))
    }

    @Test
    fun deviceRestartIsMoreThanAMinuteBetweenBoots() {
        val boot = 1_796_201_881_001L
        assertFalse(SessionJournal.deviceRestarted(boot, boot + 3_000))
        assertTrue(SessionJournal.deviceRestarted(boot, boot + 10 * 60_000))
        assertNull(RussiaDirectRuntime.readMark("57000:abc").second)
    }
}
