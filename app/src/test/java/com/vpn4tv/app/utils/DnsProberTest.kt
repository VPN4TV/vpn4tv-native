package com.vpn4tv.app.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsProberTest {
    private val candidates = DnsProviders.dohProbeCandidates

    @Test
    fun `Quad9 answering wins both roles at once`() {
        val asked = mutableListOf<String>()
        val choice = DnsProber.chooseDoh(candidates) { asked += it; true }
        assertEquals("https://9.9.9.9/dns-query", choice.winner)
        assertEquals("9.9.9.9", choice.ip)
        assertEquals(listOf("https://9.9.9.9/dns-query"), asked)
    }

    @Test
    fun `Quad9 blocked on 443 and AdGuard winning by name never gives dns-direct 9_9_9_9`() {
        // Support chat 2026-11-16: the old guess handed dns-direct the IP whose DoH had just failed.
        val alive = setOf("https://dns.adguard-dns.com/dns-query", "https://8.8.8.8/dns-query")
        val asked = mutableListOf<String>()
        val choice = DnsProber.chooseDoh(candidates) { asked += it; it in alive }
        assertEquals("https://dns.adguard-dns.com/dns-query", choice.winner)
        assertEquals("8.8.8.8", choice.ip)
        // After the winner by name only IP-hosted candidates are asked: dns.google is skipped.
        assertFalse("https://dns.google/dns-query" in asked)
    }

    @Test
    fun `no IP answering leaves dns-direct to UDP`() {
        val choice = DnsProber.chooseDoh(candidates) { it == "https://dns.adguard-dns.com/dns-query" }
        assertEquals("https://dns.adguard-dns.com/dns-query", choice.winner)
        assertNull(choice.ip)
    }

    @Test
    fun `nothing answering gives neither`() {
        val choice = DnsProber.chooseDoh(candidates) { false }
        assertNull(choice.winner)
        assertNull(choice.ip)
    }

    @Test
    fun `the UDP query asks for an A record with recursion`() {
        val q = DnsProber.dnsQuery(id = 0x1234, name = "example.com")
        val expected = byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0,
            7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(),
            'l'.code.toByte(), 'e'.code.toByte(), 3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0, 0x00, 0x01, 0x00, 0x01)
        assertArrayEquals(expected, q)
    }

    @Test
    fun `an answer must match the id, carry the response bit and no format or server error`() {
        val q = DnsProber.dnsQuery(id = 0x1234, name = "example.com")
        fun reply(id0: Int, flags: Int, rcode: Int) =
            byteArrayOf(id0.toByte(), 0x34, flags.toByte(), rcode.toByte(), 0, 1, 0, 1, 0, 0, 0, 0)
        assertTrue(DnsProber.isDnsAnswer(q, reply(0x12, 0x81, 0x80), 12))
        assertTrue(DnsProber.isDnsAnswer(q, reply(0x12, 0x81, 0x83), 12)) // NXDOMAIN is still an answer
        assertFalse(DnsProber.isDnsAnswer(q, reply(0x99, 0x81, 0x80), 12)) // someone else's id
        assertFalse(DnsProber.isDnsAnswer(q, reply(0x12, 0x01, 0x80), 12)) // not a response
        assertFalse(DnsProber.isDnsAnswer(q, reply(0x12, 0x81, 0x82), 12)) // SERVFAIL
        assertFalse(DnsProber.isDnsAnswer(q, reply(0x12, 0x81, 0x80), 8)) // truncated
    }

    private fun servers() = org.json.JSONArray()
        .put(org.json.JSONObject().put("type", "https").put("tag", "dns-remote").put("server", "8.8.8.8").put("detour", "select"))
        .put(org.json.JSONObject().put("type", "udp").put("tag", "dns-direct").put("server", "9.9.9.9"))
        .put(org.json.JSONObject().put("type", "fakeip").put("tag", "dns-fakeip"))

    private fun remote(servers: org.json.JSONArray) = servers.getJSONObject(0)
    private fun direct(servers: org.json.JSONArray) = servers.getJSONObject(1)

    @Test
    fun `a probe that found no DoH leaves the tunnel's DNS as the config has it`() {
        // Report 3HMEZK, 2026-12-26: the app had started with no network, and dns-remote became plain DNS over
        // TCP to Quad9 through the tunnel, which Quad9 limits by the VPN server's address.
        val blind = DnsProber.DnsResult(
            dohUrl = "https://8.8.8.8/dns-query", udpServer = "9.9.9.9", dohWorks = false, dohIp = null, udpAnswered = true,
        )
        val servers = servers()
        DnsProber.applyTo(servers, blind)
        assertEquals("https", remote(servers).getString("type"))
        assertEquals("8.8.8.8", remote(servers).getString("server"))
        assertEquals("select", remote(servers).getString("detour"))
    }

    @Test
    fun `a probe that found a DoH does not move the tunnel's DNS to it either`() {
        val found = DnsProber.DnsResult(
            dohUrl = "https://dns.yandex.net/dns-query", udpServer = "77.88.8.8", dohWorks = true, dohIp = null,
        )
        val servers = servers()
        DnsProber.applyTo(servers, found)
        assertEquals("8.8.8.8", remote(servers).getString("server"))
    }

    @Test
    fun `the DNS past the tunnel takes the DoH by address, or the plain server that answered`() {
        val withIp = servers()
        DnsProber.applyTo(withIp, DnsProber.DnsResult("https://9.9.9.9/dns-query", "9.9.9.9", dohWorks = true, dohIp = "149.112.112.112"))
        assertEquals("https", direct(withIp).getString("type"))
        assertEquals("149.112.112.112", direct(withIp).getString("server"))
        assertEquals("/dns-query", direct(withIp).getString("path"))

        val plain = servers()
        DnsProber.applyTo(plain, DnsProber.DnsResult("https://8.8.8.8/dns-query", "8.8.4.4", dohWorks = false, dohIp = null))
        assertEquals("udp", direct(plain).getString("type"))
        assertEquals("8.8.4.4", direct(plain).getString("server"))
    }

    @Test
    fun `with no probe yet the config's own servers stay and are named`() {
        val servers = servers()
        assertEquals("through the tunnel https 8.8.8.8; past the tunnel udp 9.9.9.9", DnsProber.applyTo(servers, null))
        assertEquals("9.9.9.9", direct(servers).getString("server"))
    }

    @Test
    fun `a server that a subscription names itself is not printed`() {
        val servers = org.json.JSONArray()
            .put(org.json.JSONObject().put("type", "https").put("tag", "dns-remote").put("server", "dns.provider.example"))
        assertEquals("through the tunnel https (its own)", DnsProber.applyTo(servers, null))
    }

    @Test
    fun `the report says what the probe found and how long ago`() {
        val now = 10L * 3600_000
        assertEquals("probe not finished", DnsProber.describe(null, now))
        val blind = DnsProber.DnsResult(
            "https://8.8.8.8/dns-query", "8.8.8.8", dohWorks = false, dohIp = null, udpAnswered = false,
            at = now - (5 * 60 + 12) * 60_000L,
        )
        assertEquals("probe 5 h 12 min ago: doh none, doh by address none, plain none", DnsProber.describe(blind, now))
        val fine = DnsProber.DnsResult(
            "https://9.9.9.9/dns-query", "9.9.9.9", dohWorks = true, dohIp = "9.9.9.9", udpAnswered = true, at = now - 3 * 60_000L,
        )
        assertEquals("probe 3 min ago: doh 9.9.9.9, doh by address 9.9.9.9, plain 9.9.9.9", DnsProber.describe(fine, now))
        assertEquals("probe under a minute ago: doh dns.adguard-dns.com, doh by address none, plain 8.8.8.8",
            DnsProber.describe(fine.copy(dohUrl = "https://dns.adguard-dns.com/dns-query", dohIp = null, udpServer = "8.8.8.8", at = now - 5_000), now))
    }
}
