package com.vpn4tv.app.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class BridgeCheckTest {
    private val base = 20340

    @Test
    fun theBridgePortsOfAConfigAreItsOutboundsToTheBridgeHost() {
        val config = """{"outbounds":[
            {"type":"selector","tag":"select","outbounds":["a","b"]},
            {"type":"vless","tag":"a","server":"127.0.0.127","server_port":20341},
            {"type":"vless","tag":"b","server":"127.0.0.127","server_port":20340},
            {"type":"socks","tag":"c","server":"127.0.0.127","server_port":21340},
            {"type":"socks","tag":"d","server":"127.0.0.127","server_port":21340},
            {"type":"vless","tag":"e","server":"203.0.113.1","server_port":443},
            {"type":"direct","tag":"direct"}]}"""
        assertEquals(listOf(20340, 20341, 21340), BridgeCheck.portsOf(config))
        assertEquals(emptyList<Int>(), BridgeCheck.portsOf("not json"))
    }

    @Test
    fun aPortTellsItsBridge() {
        assertEquals("xray", BridgeCheck.bridgeOf(20340, base))
        assertEquals("xray", BridgeCheck.bridgeOf(21339, base))
        assertEquals("outline", BridgeCheck.bridgeOf(21340, base))
        assertEquals("wireproxy", BridgeCheck.bridgeOf(22340, base))
        assertEquals("olcrtc", BridgeCheck.bridgeOf(23340, base))
        assertEquals("trusttunnel", BridgeCheck.bridgeOf(24340, base))
    }

    @Test
    fun theLineGroupsPortsByBridge() {
        val line = BridgeCheck.line(
            listOf(20340, 20341, 21340),
            base,
            mapOf(20340 to "accepts in 2 ms", 20341 to "no answer in 1.5 s", 21340 to "refused"),
        )
        assertEquals("bridges: xray :20340 accepts in 2 ms, :20341 no answer in 1.5 s; outline :21340 refused", line)
        val many = BridgeCheck.line((0 until 30).map { base + it }, base, emptyMap())
        assertTrue(many, many.endsWith("; 6 more not checked"))
    }

    @Test
    fun aProbeTellsAListenerFromNone() {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 50, loopback).use { listener ->
            assertTrue(BridgeCheck.probe(listener.localPort, "127.0.0.1").startsWith("accepts in "))
        }
        val free = ServerSocket(0, 50, loopback).use { it.localPort }
        assertEquals("refused", BridgeCheck.probe(free, "127.0.0.1"))
        // A listener whose queue is full and that takes nothing: the case of 2026-11-26. On macOS a full
        // queue refuses, on Linux it drops: either way not "accepts".
        ServerSocket(0, 1, loopback).use { listener ->
            val held = (0 until 4).mapNotNull {
                try {
                    java.net.Socket().apply { connect(java.net.InetSocketAddress(loopback, listener.localPort), 300) }
                } catch (e: Exception) {
                    null
                }
            }
            try {
                val result = BridgeCheck.probe(listener.localPort, "127.0.0.1", 300)
                assertTrue(result, result == "no answer in 0.3 s" || result == "refused" || result.startsWith("accepts"))
            } finally {
                held.forEach { it.close() }
            }
        }
    }
}
