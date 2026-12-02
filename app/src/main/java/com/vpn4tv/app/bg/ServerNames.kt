package com.vpn4tv.app.bg

import android.net.Network
import android.os.Build
import com.vpn4tv.app.converter.HwidService
import com.vpn4tv.app.utils.DnsProber
import com.vpn4tv.app.utils.DnsProviders
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The names of the servers in a config, for support: at every start and
 * reload, how each got its addresses ([startLine]); in the report, what each
 * DNS server says about them at that moment ([reportLines]).
 *
 * Why: report BSVV84 (2026-12-02, a Haier TV, a key of another service):
 * every connection failed with "lookup …: NXDOMAIN", and the report could
 * tell neither which names those were nor which DNS server said so (the
 * addresses pinned at the start, or dns-direct). The names are the key's
 * servers, the provider's, not the user's; no address goes in, only counts.
 */
object ServerNames {
    /** A server [name] in the config: whose it is ([owner], a tag), and the DNS server the core asks for it ([resolver], a tag). */
    data class Server(val name: String, val owner: String, val resolver: String)

    private val address4 = Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")
    private const val LISTED = 8
    private const val REPORT_NAMES = 8
    private const val REPORT_MS = 12_000L
    private const val ASK_MS = 4_000

    internal fun isName(server: String): Boolean =
        server.isNotBlank() && !server.contains(':') && !server.matches(address4) && server != "localhost"

    private fun resolverTag(value: Any?): String = when (value) {
        is String -> value
        is JSONObject -> value.optString("server", "")
        else -> ""
    }

    /** Every server name in [config]: the outbounds' servers and the endpoints' peers (WireGuard), in the config's order. */
    internal fun servers(config: JSONObject): List<Server> {
        val default = resolverTag(config.optJSONObject("route")?.opt("default_domain_resolver")).ifEmpty { "the default DNS server" }
        val out = ArrayList<Server>()
        fun add(name: String, owner: JSONObject, resolverFrom: JSONObject) {
            if (!isName(name)) return
            out.add(Server(name, owner.optString("tag", owner.optString("type")), resolverTag(resolverFrom.opt("domain_resolver")).ifEmpty { default }))
        }
        config.optJSONArray("outbounds")?.let { outbounds ->
            for (i in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(i) ?: continue
                add(outbound.optString("server", ""), outbound, outbound)
            }
        }
        config.optJSONArray("endpoints")?.let { endpoints ->
            for (i in 0 until endpoints.length()) {
                val endpoint = endpoints.optJSONObject(i) ?: continue
                val peers = endpoint.optJSONArray("peers") ?: continue
                for (j in 0 until peers.length()) {
                    peers.optJSONObject(j)?.let { add(it.optString("address", ""), endpoint, endpoint) }
                }
            }
        }
        return out
    }

    private fun dnsServer(config: JSONObject, tag: String): JSONObject? {
        val servers = config.optJSONObject("dns")?.optJSONArray("servers") ?: return null
        for (i in 0 until servers.length()) {
            val server = servers.optJSONObject(i) ?: continue
            if (server.optString("tag") == tag) return server
        }
        return null
    }

    /** The addresses a hosts-type DNS server [server] holds for [name], or null when it holds none. */
    private fun pinned(server: JSONObject, name: String): Int? {
        val predefined = server.optJSONObject("predefined") ?: return null
        val key = predefined.keys().asSequence().firstOrNull { it.trimEnd('.').equals(name.trimEnd('.'), ignoreCase = true) } ?: return null
        return when (val value = predefined.opt(key)) {
            is org.json.JSONArray -> value.length()
            is String -> 1
            else -> null
        }
    }

    /** "dns-direct (https 9.9.9.9)", "dns-hosts (2 addresses pinned)". */
    internal fun describeResolver(config: JSONObject, server: Server): String {
        val dns = dnsServer(config, server.resolver) ?: return server.resolver
        val type = dns.optString("type")
        if (type == "hosts") {
            val count = pinned(dns, server.name)
            return "${server.resolver} (" + (if (count == null) "nothing pinned for it" else "$count pinned") + ")"
        }
        val address = dns.optString("server").takeIf { it.isNotEmpty() }?.let { " $it" }.orEmpty()
        return "${server.resolver} ($type$address)"
    }

    private fun listed(items: List<String>): String =
        items.take(LISTED).joinToString("; ") + if (items.size > LISTED) "; and ${items.size - LISTED} more" else ""

    /**
     * One line for the notes at a start or reload: how many server names the
     * config has, how many got addresses from the DoH chain now, and by name
     * the ones that did not ([how]: HwidService.preResolveHosts' words) or
     * that the core resolves by itself (no pin: an endpoint's peer, or the
     * chain had nothing at all).
     */
    internal fun startLine(config: JSONObject, how: Map<String, String>): String {
        val servers = servers(config).distinctBy { it.name.lowercase() }
        if (servers.isEmpty()) return "server names: none, the config gives addresses"
        val pinnedNow = ArrayList<String>()
        val pinnedStored = ArrayList<String>()
        val notPinned = ArrayList<String>()
        for (server in servers) {
            val words = how[server.name]
            val byHosts = dnsServer(config, server.resolver)?.optString("type") == "hosts"
            when {
                byHosts && words == null -> pinnedNow.add(server.name)
                byHosts -> pinnedStored.add("${server.name} ($words)")
                else -> notPinned.add("${server.name} [${server.owner}] by ${describeResolver(config, server)}" + words?.let { " ($it)" }.orEmpty())
            }
        }
        val parts = ArrayList<String>()
        parts.add("server names: ${servers.size}")
        parts.add("answered now ${pinnedNow.size}")
        if (pinnedStored.isNotEmpty()) parts.add("pinned from a stored answer ${pinnedStored.size}: ${listed(pinnedStored)}")
        if (notPinned.isNotEmpty()) parts.add("left to the core ${notPinned.size}: ${listed(notPinned)}")
        return parts.joinToString("; ")
    }

    // ---- at the report

    /** What the network's own DNS says, past the VPN when [network] is given. */
    @Suppress("DEPRECATION") // DnsResolver.getInstance: the only way to the rcode on Android 10–15
    private fun askNetwork(name: String, network: Network?): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val latch = CountDownLatch(1)
            val said = java.util.concurrent.atomic.AtomicReference("no answer in ${ASK_MS / 1000} s")
            val cancel = android.os.CancellationSignal()
            android.net.DnsResolver.getInstance().rawQuery(
                network, java.net.IDN.toASCII(name), android.net.DnsResolver.CLASS_IN, android.net.DnsResolver.TYPE_A,
                android.net.DnsResolver.FLAG_NO_CACHE_LOOKUP, java.util.concurrent.Executor { it.run() }, cancel,
                object : android.net.DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        said.set(HwidService.outcomeOf(rcode, HwidService.parseDnsAnswers(answer).size))
                        latch.countDown()
                    }

                    override fun onError(error: android.net.DnsResolver.DnsException) {
                        said.set("no answer (error ${error.code})")
                        latch.countDown()
                    }
                },
            )
            if (!latch.await(ASK_MS.toLong(), TimeUnit.MILLISECONDS)) cancel.cancel()
            return said.get()
        }
        return try {
            val found = if (network != null) network.getAllByName(name) else java.net.InetAddress.getAllByName(name)
            val v4 = found.count { it is java.net.Inet4Address }
            HwidService.outcomeOf(0, v4)
        } catch (e: java.net.UnknownHostException) {
            "not found (UnknownHostException)"
        }
    }

    /** What dns-direct (or whatever the core asks for [server]) says now, asked the way its type says. */
    private fun askResolver(config: JSONObject, server: Server, network: Network?): String? {
        val dns = dnsServer(config, server.resolver) ?: return null
        val address = dns.optString("server")
        return when (dns.optString("type")) {
            "hosts" -> null
            "https" -> {
                val said = HwidService.askDoH(
                    DnsProviders.Endpoint("https://$address${dns.optString("path", "/dns-query").ifEmpty { "/dns-query" }}", wire = true),
                    server.name, network, ASK_MS,
                ).outcome
                // The core speaks HTTP/2; the app's HTTP/1.1 gets 505 from Quad9 whatever the name. Ask the same
                // server over TLS (853), else plain UDP, and say which: the answer is the server's, the way is not.
                if (!said.startsWith("HTTP ")) {
                    said
                } else {
                    val tls = askTls(address, server.name, network)
                    if (!tls.startsWith("no answer")) "$tls (asked over TLS, 853: its DoH refuses HTTP/1.1)" else "${askUdp(address, server.name, network)} (asked by UDP: its DoH refuses HTTP/1.1, TLS on 853 $tls)"
                }
            }
            "udp" -> askUdp(address, server.name, network)
            else -> "not asked (${dns.optString("type")})"
        }
    }

    /** DNS over TLS (RFC 7858) to [address]:853, by [network]: the answer's words. */
    private fun askTls(address: String, name: String, network: Network?): String = try {
        val plain = network?.socketFactory?.createSocket() ?: java.net.Socket()
        plain.connect(java.net.InetSocketAddress(java.net.InetAddress.getByName(address), 853), ASK_MS)
        plain.soTimeout = ASK_MS
        (javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory)
            .createSocket(plain, address, 853, true).use { tls ->
                val query = DnsProber.dnsQuery((Math.random() * 0xFFFF).toInt(), java.net.IDN.toASCII(name))
                val out = java.io.DataOutputStream(tls.getOutputStream())
                out.writeShort(query.size)
                out.write(query)
                out.flush()
                val input = java.io.DataInputStream(tls.getInputStream())
                val reply = ByteArray(input.readUnsignedShort())
                input.readFully(reply)
                if (reply.size < 12) "a short answer" else HwidService.outcomeOf(HwidService.dnsRcode(reply), HwidService.parseDnsAnswers(reply).size)
            }
    } catch (e: Exception) {
        "no answer (${e.javaClass.simpleName})"
    }

    private fun askUdp(address: String, name: String, network: Network?): String = try {
        java.net.DatagramSocket().use { socket ->
            network?.bindSocket(socket)
            socket.soTimeout = ASK_MS
            val query = DnsProber.dnsQuery((Math.random() * 0xFFFF).toInt(), java.net.IDN.toASCII(name))
            socket.send(java.net.DatagramPacket(query, query.size, java.net.InetAddress.getByName(address), 53))
            val buffer = ByteArray(1500)
            val packet = java.net.DatagramPacket(buffer, buffer.size)
            socket.receive(packet)
            val reply = buffer.copyOf(packet.length)
            if (reply.size < 12) "a short answer" else HwidService.outcomeOf(HwidService.dnsRcode(reply), HwidService.parseDnsAnswers(reply).size)
        }
    } catch (e: Exception) {
        "no answer (${e.javaClass.simpleName})"
    }

    /** The first DoH address of each provider the app's chain uses. */
    private val reportChain: List<DnsProviders.Endpoint> =
        DnsProviders.PROVIDERS.filterNot { it.lastResort }.mapNotNull { p -> p.dohUrls.firstOrNull()?.let { DnsProviders.Endpoint(it, wire = true) } }

    /**
     * The report's lines about the server names of [configText]: for each
     * (the first [REPORT_NAMES]), the DNS server the core asks and what it
     * says now, what the network's own DNS says, and the DoH chain's answers,
     * all asked past the VPN by [network] when it is given. At most
     * [REPORT_MS] in all; a question still open then says so.
     */
    fun reportLines(configText: String?, source: String, network: Network?, way: String): List<String> {
        if (configText.isNullOrBlank()) return listOf("server names: no config to read")
        val config = try {
            JSONObject(configText)
        } catch (e: Exception) {
            return listOf("server names: the config not read (${e.javaClass.simpleName})")
        }
        val servers = servers(config).distinctBy { it.name.lowercase() }
        if (servers.isEmpty()) return listOf("server names: none in $source, it gives addresses")
        val asked = servers.take(REPORT_NAMES)
        val pool = Executors.newFixedThreadPool(minOf(12, asked.size * 3))
        try {
            val jobs = asked.map { server ->
                Triple(
                    pool.submit(Callable { askResolver(config, server, network) }),
                    pool.submit(Callable { askNetwork(server.name, network) }),
                    pool.submit(Callable { HwidService.chainWords(HwidService.askDoHChain(server.name, network, reportChain, ASK_MS)) }),
                )
            }
            val deadline = System.currentTimeMillis() + REPORT_MS
            fun <T> take(future: java.util.concurrent.Future<T>): String? = try {
                future.get(maxOf(deadline - System.currentTimeMillis(), 1), TimeUnit.MILLISECONDS)?.toString()
            } catch (e: java.util.concurrent.TimeoutException) {
                "no answer in ${REPORT_MS / 1000} s"
            } catch (e: Exception) {
                "not asked (${(e.cause ?: e).javaClass.simpleName})"
            }
            val lines = ArrayList<String>()
            lines.add("server names in $source: ${servers.size}" + (if (servers.size > asked.size) ", the first ${asked.size} asked" else "") + ", $way:")
            asked.zip(jobs).forEach { (server, job) ->
                val resolver = take(job.first)?.let { ": $it" }.orEmpty()
                lines.add(
                    "  ${server.name} [${server.owner}]: the core asks ${describeResolver(config, server)}$resolver; " +
                        "the network's DNS: ${take(job.second)}; DoH: ${take(job.third)}",
                )
            }
            return lines
        } finally {
            pool.shutdownNow()
        }
    }
}
