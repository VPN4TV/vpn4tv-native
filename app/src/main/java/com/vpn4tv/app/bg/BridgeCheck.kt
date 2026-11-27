package com.vpn4tv.app.bg

import org.json.JSONObject
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * For "Send to support": whether each local bridge of the running config takes
 * a connection, port by port, at the moment of the report. A connect that is
 * refused means nothing listens there; one that gets no answer means the port
 * is held but nothing takes connections on it (or the device drops them).
 *
 * Why: support case of 2026-11-26 (a SaluteTV, Android 9): every connection of
 * the core to the xray bridge's port ended in "i/o timeout", and the report
 * could not tell a bridge that had stopped from a port the firmware drops; the
 * same bridge on the test box takes a connection in 2 ms.
 *
 * The core dials a bridge without tying the socket to an interface (a loopback
 * address is never bound, whatever bind_interface says), so a plain connect
 * from the app is the same way in.
 */
object BridgeCheck {
    private const val HOST = "127.0.0.127"
    internal const val TIMEOUT_MS = 1500
    internal const val MAX_PORTS = 24

    /** The bridge ports of the config the core runs; set at every start and reload. */
    @Volatile
    var ports: List<Int> = emptyList()

    /** The ports of the outbounds to a local bridge, ascending, once each. */
    internal fun portsOf(config: String): List<Int> = try {
        val outbounds = JSONObject(config).optJSONArray("outbounds")
        val found = sortedSetOf<Int>()
        if (outbounds != null) {
            for (i in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(i) ?: continue
                if (outbound.optString("server") != HOST) continue
                val port = outbound.optInt("server_port", 0)
                if (port in 1..65535) found.add(port)
            }
        }
        found.toList()
    } catch (e: Exception) {
        emptyList()
    }

    /** Which bridge a port is: the generators put each in its own thousand above the base. */
    internal fun bridgeOf(port: Int, base: Int): String = when ((port - base) / 1000) {
        0 -> "xray"
        1 -> "outline"
        2 -> "wireproxy"
        3 -> "olcrtc"
        4 -> "trusttunnel"
        else -> "bridge"
    }

    /** "bridges: xray :20340 accepts in 2 ms, :20341 no answer in 1.5 s; outline :21340 refused". */
    internal fun line(ports: List<Int>, base: Int, results: Map<Int, String>): String {
        val shown = ports.take(MAX_PORTS)
        val byBridge = LinkedHashMap<String, MutableList<String>>()
        for (port in shown) {
            byBridge.getOrPut(bridgeOf(port, base)) { ArrayList() }.add(":$port ${results[port] ?: "not checked"}")
        }
        val more = if (ports.size > shown.size) "; ${ports.size - shown.size} more not checked" else ""
        return "bridges: " + byBridge.entries.joinToString("; ") { (bridge, checks) -> "$bridge ${checks.joinToString(", ")}" } + more
    }

    /** One port: "accepts in N ms", "refused", "no answer in 1.5 s", or the error. */
    internal fun probe(port: Int, host: String = HOST, timeoutMs: Int = TIMEOUT_MS): String {
        val startedAt = System.nanoTime()
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            "accepts in ${(System.nanoTime() - startedAt) / 1_000_000} ms"
        } catch (e: SocketTimeoutException) {
            "no answer in ${timeoutMs / 1000.0} s"
        } catch (e: ConnectException) {
            if (e.message?.contains("ECONNREFUSED") == true || e.message?.contains("refused", ignoreCase = true) == true) {
                "refused"
            } else {
                "not connected: ${e.message}"
            }
        } catch (e: Exception) {
            "not connected: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    /** The line for the report, null when the running config has no bridge. Up to [TIMEOUT_MS] and a bit. */
    fun reportLine(base: Int): String? {
        val ports = ports
        if (ports.isEmpty()) return null
        val shown = ports.take(MAX_PORTS)
        val pool = Executors.newFixedThreadPool(minOf(8, shown.size))
        return try {
            val futures = shown.associateWith { port -> pool.submit(Callable { probe(port) }) }
            val results = futures.mapValues { (_, future) ->
                try {
                    future.get(TIMEOUT_MS * 3L, TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    "not checked: ${e.javaClass.simpleName}"
                }
            }
            line(ports, base, results)
        } finally {
            pool.shutdownNow()
        }
    }
}
