package com.vpn4tv.app.trusttunnel

import android.os.Build
import android.util.Log
import com.adguard.trusttunnel.CertificateVerificator
import com.adguard.trusttunnel.DeepLink
import com.adguard.trusttunnel.VpnClient
import com.adguard.trusttunnel.VpnClientListener
import com.adguard.trusttunnel.VpnState
import org.json.JSONObject

/**
 * TrustTunnel (AdGuard's HTTP/2 + HTTP/3 VPN protocol) as a bridge under
 * sing-box — the same shape as xray, outline, wireproxy and olcrtc: one local
 * SOCKS5 per link, sing-box routes to it through a socks outbound and keeps
 * the TUN. The library is vendored as app/libs/trusttunnel-client.aar, built
 * from source by .scripts/build_trusttunnel.sh with our one JNI patch: a
 * start without a TUN descriptor selects the SOCKS listener (upstream's
 * Android adapter only ever ran in TUN mode).
 *
 * Each tt:// link is decoded by the library into an `[endpoint]` TOML; we
 * append the `[listener.socks]` section and the top-level fields the CLI
 * insists on. The library's upstream sockets are protected through
 * [protect], which the service wires to VpnService.protect — without it the
 * tunnel would loop back through sing-box's TUN.
 */
object TrustTunnelBridge {

    private const val TAG = "TrustTunnelBridge"

    const val SOCKS_HOST = "127.0.0.127"

    /**
     * The library's "system" DNS proxy sends here: a closed port on the
     * loopback (below 1024, so no app can take it). That proxy listens on
     * 127.0.0.1 without a password whatever the link holds, and its upstream
     * sockets are not protected: with the default upstream (AdGuard's, nobody
     * sets system servers here) an app outside the VPN could send it a query
     * that goes into our TUN, sing-box's hijack-dns and dns-remote through the
     * selected server, and read that server's /24 from the answer
     * (o-o.myaddr.l.google.com). The library asks this proxy only while the
     * endpoint is down or for excluded domains, and we have no exclusions.
     */
    private const val SYSTEM_DNS_DEAD_END = "127.0.0.1:9"

    /** The AAR declares minSdk 24; the app runs on 23. Never touch it below 24. */
    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= 24

    private class Endpoint(val port: Int, val client: VpnClient)

    private val clients = mutableListOf<Endpoint>()

    @Volatile private var running = false

    fun isRunning(): Boolean = running

    /**
     * Start one client per endpoint in [configJson]. [protect] is called for
     * every upstream socket the library opens; return false and the library
     * treats the socket as unusable. [onConnected] gets an endpoint's port
     * each time its client has connected, the first time and after a lost
     * connection: until then the listener refuses requests. Called on the
     * library's thread, so it must return at once.
     */
    @Synchronized
    fun start(configJson: String, protect: (Int) -> Boolean, onConnected: (port: Int) -> Unit = {}) {
        if (!isSupported) throw IllegalStateException("TrustTunnel needs Android 7.0 or newer")
        if (running) {
            Log.w(TAG, "start() called while already running — stopping first")
            stop()
        }
        val endpoints = JSONObject(configJson).getJSONArray("endpoints")
        if (endpoints.length() == 0) throw IllegalArgumentException("no TrustTunnel endpoints")
        // One setting for the whole process, read by each client's DNS handler at start.
        VpnClient.setSystemDnsServers(listOf(SYSTEM_DNS_DEAD_END), null)
        val verificator = CertificateVerificator()
        try {
            // A link the library does not take leaves its server out, the others work.
            var firstError: Exception? = null
            for (i in 0 until endpoints.length()) try {
                val entry = endpoints.getJSONObject(i)
                val port = entry.getInt("port")
                val toml = buildToml(entry.getString("url"), port, entry.optString("username"), entry.optString("password"))
                val client = VpnClient(toml, object : VpnClientListener {
                    override fun protectSocket(fd: Int): Boolean = protect(fd)
                    override fun verifyCertificate(certificate: ByteArray?, rawChain: List<ByteArray?>?): Boolean =
                        verificator.verifyCertificate(certificate, rawChain)
                    override fun onStateChanged(state: Int) {
                        val now = VpnState.getByCode(state)
                        Log.i(TAG, "endpoint $i: $now")
                        if (now == VpnState.CONNECTED) onConnected(port)
                    }
                    // One line per tunnelled connection — debug only, or it
                    // drowns everything else in logcat.
                    override fun onConnectionInfo(info: String) {
                        Log.d(TAG, "endpoint $i: $info")
                    }
                })
                // null TUN → SOCKS-only (our JNI patch).
                if (!client.start(null)) {
                    client.close()
                    throw IllegalStateException("TrustTunnel endpoint $i failed to start")
                }
                clients.add(Endpoint(port, client))
                Log.i(TAG, "endpoint $i: SOCKS5 on $SOCKS_HOST:$port")
            } catch (e: Exception) {
                Log.e(TAG, "endpoint $i left out: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
                if (firstError == null) firstError = e
            }
            firstError?.let { if (clients.isEmpty()) throw it }
            running = true
        } catch (e: Exception) {
            stopLocked()
            throw e
        }
    }

    /**
     * `[endpoint]` from the link plus what the SOCKS mode needs. The library
     * refuses a config without vpn_mode. The kill switch must be on: while
     * the client recovers a lost or never-made connection, the listener
     * without it holds a request up to 3 s and then sends it out directly,
     * from the device's own address (bypass_until_connected), around the
     * tunnel. With it the request is refused, and sing-box fails over to
     * another outbound or reports the error. In SOCKS mode it changes nothing
     * else on Android: no routes, no firewall.
     */
    private fun buildToml(link: String, port: Int, username: String, password: String): String {
        val endpointToml = TtToml.withoutDnsUpstreams(DeepLink.decode(link))
        return buildString {
            append("vpn_mode = \"general\"\n")
            append("killswitch_enabled = true\n")
            append(endpointToml.trimEnd()).append('\n')
            append("\n[listener.socks]\n")
            append("address = \"").append(SOCKS_HOST).append(':').append(port).append("\"\n")
            // The loopback is shared by every app on the device; see BridgeAuth.
            // The library's SOCKS listener then accepts username/password only.
            if (username.isNotEmpty()) {
                append("username = ").append(tomlString(username)).append('\n')
                append("password = ").append(tomlString(password)).append('\n')
            }
        }
    }

    private fun tomlString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    @Synchronized
    fun stop() {
        if (!running && clients.isEmpty()) return
        stopLocked()
    }

    private fun stopLocked() {
        for (endpoint in clients) {
            try {
                endpoint.client.stop()
                endpoint.client.close()
            } catch (e: Exception) {
                Log.w(TAG, "stop endpoint on port ${endpoint.port}: ${e.message}")
            }
        }
        clients.clear()
        running = false
        Log.i(TAG, "trusttunnel bridge stopped")
    }
}

/**
 * The TOML a tt:// link decodes to, minus `dns_upstreams`. With them the
 * library raises its own DNS proxy: a listener on 127.0.0.1 with no password
 * that resolves through the tunnel, so any app on the device could learn the
 * server's exit address from it (and its UDP relay takes any socket of this
 * process). sing-box does the app's DNS anyway, and a name in a CONNECT is
 * resolved by the TrustTunnel endpoint.
 */
internal object TtToml {
    private val key = Regex("^\\s*dns_upstreams\\s*=")

    fun withoutDnsUpstreams(toml: String): String {
        val kept = mutableListOf<String>()
        var inArray = false
        for (line in toml.lines()) {
            if (inArray) {
                if (line.contains(']')) inArray = false
                continue
            }
            if (key.containsMatchIn(line)) {
                val value = line.substringAfter('=')
                // A multi-line array: skip up to its closing bracket.
                if (value.contains('[') && !value.contains(']')) inArray = true
                continue
            }
            kept += line
        }
        return kept.joinToString("\n")
    }
}
