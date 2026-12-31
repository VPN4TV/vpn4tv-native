package com.vpn4tv.app.bg

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FakeAddressesTest {
    private val withFakeDns = """{"inbounds":[{"type":"tun","tag":"tun-in"}],"dns":{"servers":[{"type":"https","tag":"dns-remote"},
        {"type":"https","tag":"dns-direct"},{"type":"fakeip","tag":"dns-fakeip","inet4_range":"198.18.0.0/15","inet6_range":"fc00::/18"}],
        "rules":[{"outbound":"any","server":"dns-direct"},{"query_type":["A","AAAA"],"server":"dns-fakeip"}]},
        "experimental":{"cache_file":{"enabled":true,"store_fakeip":true}}}"""
    private val without = """{"inbounds":[{"type":"tun","tag":"tun-in"}],"dns":{"servers":[{"type":"https","tag":"dns-remote"},
        {"type":"https","tag":"dns-direct"}],"rules":[{"outbound":"any","server":"dns-direct"}]}}"""

    @Before
    fun newProcess() = FakeAddresses.forget()

    @Test
    fun aConfigAfterFakeDnsStillKnowsTheAddressesGivenOut() {
        assertSame(withFakeDns, FakeAddresses.forStart(withFakeDns, now = 1_000))
        val next = JSONObject(FakeAddresses.forStart(without, now = 500_000))
        val servers = next.getJSONObject("dns").getJSONArray("servers")
        assertEquals(3, servers.length())
        assertEquals("fakeip", servers.getJSONObject(2).getString("type"))
        assertEquals("198.18.0.0/15", servers.getJSONObject(2).getString("inet4_range"))
        assertEquals("fc00::/18", servers.getJSONObject(2).getString("inet6_range"))
        assertTrue(next.getJSONObject("experimental").getJSONObject("cache_file").getBoolean("store_fakeip"))
        // Known, not given out: no rule asks the server.
        assertNull(FakeAddresses.serverAsked(next.toString()))
        assertEquals(1, next.getJSONObject("dns").getJSONArray("rules").length())
        // The next one within the hour as well, counted from the end of the config that gave them out.
        assertTrue(FakeAddresses.forStart(without, now = 500_000 + FakeAddresses.KEPT_MS).contains("fakeip"))
        assertSame(without, FakeAddresses.forStart(without, now = 500_001 + FakeAddresses.KEPT_MS))
    }

    @Test
    fun theServerIsTakenOverAsItWas() {
        // With other ranges the core forgets the names it has given addresses to.
        FakeAddresses.forStart(withFakeDns.replace(",\"inet6_range\":\"fc00::/18\"", ""), now = 1_000)
        val servers = JSONObject(FakeAddresses.forStart(without, now = 2_000)).getJSONObject("dns").getJSONArray("servers")
        assertEquals("198.18.0.0/15", servers.getJSONObject(2).getString("inet4_range"))
        assertTrue(servers.getJSONObject(2).isNull("inet6_range"))
    }

    @Test
    fun withoutFakeDnsBeforeNothingChanges() {
        assertSame(without, FakeAddresses.forStart(without, now = 1_000))
        assertSame(without, FakeAddresses.forStart(without, now = 2_000))
    }

    @Test
    fun aConfigOfAnotherProviderAndTheProxyModeStayAsTheyAre() {
        val another = """{"inbounds":[{"type":"tun"}],"dns":{"servers":[{"address":"tls://1.1.1.1","tag":"google"}]}}"""
        val proxy = without.replace("\"type\":\"tun\",\"tag\":\"tun-in\"", "\"type\":\"socks\",\"tag\":\"socks-in\"")
        FakeAddresses.forStart(withFakeDns, now = 1_000)
        assertSame(another, FakeAddresses.forStart(another, now = 2_000))
        assertSame(proxy, FakeAddresses.forStart(proxy, now = 3_000))
    }
}
