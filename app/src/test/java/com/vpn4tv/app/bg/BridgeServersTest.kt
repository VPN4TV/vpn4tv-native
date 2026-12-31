package com.vpn4tv.app.bg

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeServersTest {
    private val sidecars = mapOf(
        "xray" to """{"inbounds":[{"tag":"vless-in-0","port":41890}],"outbounds":[]}""",
        "wireproxy" to """{"endpoints":[{"ini":"[Interface]","port":44890}]}""",
        "outline" to null,
    )

    private fun profile(vararg own: String) = """{"outbounds":[
        {"type":"selector","tag":"select"},{"type":"urltest","tag":"auto"},
        ${own.joinToString("") { "$it," }}
        {"type":"vless","tag":"EE1MOBILE","server":"127.0.0.127","server_port":41890},
        {"type":"socks","tag":"EE1AWG","server":"127.0.0.127","server_port":44890},
        {"type":"direct","tag":"direct"}]}"""

    @Test
    fun `a server the core reaches itself is enough, whatever failed`() {
        val own = """{"type":"hysteria2","tag":"EE1H","server":"203.0.113.7","server_port":443}"""
        assertTrue(BridgeServers.othersLeft(profile(own), sidecars, setOf("xray", "wireproxy")))
    }

    @Test
    fun `a server of another bridge is enough until that one fails too`() {
        assertTrue(BridgeServers.othersLeft(profile(), sidecars, setOf("wireproxy")))
        assertTrue(BridgeServers.othersLeft(profile(), sidecars, setOf("xray")))
        assertFalse(BridgeServers.othersLeft(profile(), sidecars, setOf("xray", "wireproxy")))
    }

    @Test
    fun `a WireGuard endpoint of the core counts, an unreadable profile does not`() {
        val only = """{"outbounds":[{"type":"direct","tag":"direct"}],"endpoints":[{"type":"wireguard","tag":"wg"}]}"""
        assertTrue(BridgeServers.othersLeft(only, sidecars, setOf("xray")))
        assertFalse(BridgeServers.othersLeft("not a config", sidecars, setOf("xray")))
        assertFalse(BridgeServers.othersLeft("""{"outbounds":[{"type":"direct","tag":"direct"}]}""", sidecars, setOf("xray")))
    }
}
