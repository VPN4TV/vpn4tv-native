package com.vpn4tv.app.bg

import org.json.JSONObject

/**
 * A delay probe of one server right after its bridge's client has connected.
 *
 * A TrustTunnel client's SOCKS listener serves only while the client is
 * connected to its endpoint (the kill switch, see TrustTunnelBridge). A delay
 * probe of the core that found it otherwise failed, and the server stood with
 * a dash on the Servers screen and out of "auto" until a later round, five
 * minutes. Two ways there, both measured on 2026-12-13:
 *
 *  - An idle session. The network between the device and the endpoint (a NAT)
 *    silently drops a connection that has been idle for some minutes: between
 *    5 and 8.5 on the home network of the test, where the endpoint still held
 *    the connection open and had heard nothing of the client's packets. The
 *    client sends nothing on an idle session, so it learns from the next
 *    request: its health check goes unanswered for 7 s, then it reconnects in
 *    about 1.5 s. The core probes an idle server every ten minutes (a round
 *    skips a result younger than its five), so that request was the probe: a
 *    Mi Box on 58009 had the dash for five minutes of every fifteen.
 *  - A start. Before its first connection the client rejects a request at
 *    once, and the core's first round may reach the server earlier (a Mi
 *    Stick with the endpoint closed to it for the first 7 s; by itself the
 *    client was up in 1.0-2.4 s and the round came later in every start seen).
 *
 * Now the bridge says when a client has connected, at a start and after every
 * lost connection, and the core is asked to probe that one server again
 * ([probe], the same request as the Servers screen's for one server).
 *
 * [probe] returns false or throws when the core did not take the request: it
 * is still starting or reloading, and may have probed the server a moment ago
 * already. Asked again every [retryMs], [attempts] times at most. The first
 * request goes [settleMs] after the connection, so a round's probe that failed
 * just before it has ended and cannot erase the answer; connections of one
 * server within that time are one probe.
 *
 * Since 5.8.1 the client's library keeps its connection in use (HTTP/2: TCP
 * keepalive, a probe after 45 s of silence; HTTP/3: a health check when the
 * session has been idle for 30 s, since both ends dropped a session silent
 * for 74 s and the client did not notice; see checkTrustTunnelAar). So an
 * idle session no longer dies on the way, and the first request after idle
 * minutes no longer waits those 7 s and fails. The probe here stays for what
 * is left: a start, a connection that did die (the network changed, the
 * endpoint closed it), a reconnect of any other cause.
 */
internal class ConnectedProbes(
    private val schedule: (delayMs: Long, action: () -> Unit) -> Unit,
    private val probe: (tag: String) -> Boolean,
    private val settleMs: Long = SETTLE_MS,
    private val retryMs: Long = RETRY_MS,
    private val attempts: Int = ATTEMPTS,
) {
    private val pending = mutableSetOf<String>()
    private var session = 0

    /** The client of the server [tag] has connected. Called on the bridge's own thread: returns at once. */
    fun connected(tag: String) {
        val mine = synchronized(this) {
            if (!pending.add(tag)) return
            session
        }
        schedule(settleMs) { ask(tag, mine, 1) }
    }

    /** The bridges were stopped or started anew: what was waiting is not for them. */
    @Synchronized
    fun reset() {
        session++
        pending.clear()
    }

    private fun ask(tag: String, mine: Int, attempt: Int) {
        synchronized(this) { if (mine != session) return }
        val taken = try {
            probe(tag)
        } catch (_: Throwable) {
            false
        }
        synchronized(this) {
            if (mine != session) return
            if (taken || attempt >= attempts) {
                pending.remove(tag)
                return
            }
        }
        schedule(retryMs) { ask(tag, mine, attempt + 1) }
    }

    companion object {
        const val SETTLE_MS = 700L
        const val RETRY_MS = 1_000L

        /** A core that has not started 15 s after a client connected probes the server itself, connected. */
        const val ATTEMPTS = 15

        /**
         * The core's outbounds to the bridges listening on [host], by port: the
         * tag the core knows a bridge's endpoint by. Empty for a config that
         * does not read.
         */
        fun tagsByPort(config: String, host: String): Map<Int, String> {
            val outbounds = try {
                JSONObject(config).optJSONArray("outbounds")
            } catch (_: Exception) {
                null
            } ?: return emptyMap()
            val tags = mutableMapOf<Int, String>()
            for (i in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(i) ?: continue
                if (outbound.optString("type") != "socks" || outbound.optString("server") != host) continue
                val port = outbound.optInt("server_port", -1)
                val tag = outbound.optString("tag")
                if (port > 0 && tag.isNotEmpty()) tags[port] = tag
            }
            return tags
        }
    }
}
