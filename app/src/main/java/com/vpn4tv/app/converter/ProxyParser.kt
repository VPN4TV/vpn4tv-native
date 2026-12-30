package com.vpn4tv.app.converter

import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.net.URLDecoder

/**
 * Parses proxy URI links (vless://, hy2://, trojan://, ss://) into
 * intermediate ProxyConfig objects that can be converted to sing-box JSON.
 */
data class ProxyConfig(
    val tag: String,
    val type: String,           // "vless", "hysteria2", "trojan", "shadowsocks"
    val server: String,
    val serverPort: Int,
    val outbound: JSONObject,   // full sing-box outbound JSON
    /**
     * If non-null, this proxy uses an Xray-only transport (xhttp/splithttp).
     * The original Xray outbound JSON is kept here so the XrayBridge can run
     * it verbatim. ConfigGenerator replaces [outbound] with a sing-box socks
     * outbound pointing at the xray bridge on a unique port.
     */
    val xrayOutbound: JSONObject? = null,
    /**
     * If non-null, this proxy is a Shadowsocks endpoint that uses Outline-style
     * features (SIP002 prefix obfuscation) which neither sing-box nor xray
     * support natively. The full original ss:// URL is kept here so outline-sdk
     * can dial it; ConfigGenerator replaces [outbound] with a sing-box socks
     * outbound pointing at the outline bridge on a unique port.
     */
    val outlineUrl: String? = null,
    /**
     * If non-null, this is an Outline *dynamic* access key (ssconf://). The
     * provider rotates servers behind it, so it is never resolved at import —
     * the client fetches it before every connect. Holds the https:// form.
     */
    val outlineDynamicUrl: String? = null,
    /**
     * If non-null, this proxy is an AmneziaWG (awg 2.0) endpoint that sing-box
     * cannot handle natively. The value is a wg-quick INI string that the
     * wireproxy-awg bridge parses and runs as a userspace amneziawg-go device.
     * ConfigGenerator replaces [outbound] with a sing-box socks outbound
     * pointing at the wireproxy bridge on a unique port.
     */
    val awgIni: String? = null,
    /**
     * If non-null, this is an olcRTC link (olcrtc://): TCP over a WebRTC
     * "video call" on a whitelisted meeting service. The core parses the link
     * itself; the app only carries it to the bridge and points a socks
     * outbound at it.
     */
    val olcrtcUrl: String? = null,
    /**
     * If non-null, this is a TrustTunnel link (tt://): AdGuard's HTTP/2 +
     * HTTP/3 VPN protocol, run by the vendored TrustTunnel library as a local
     * SOCKS5 under sing-box. The library decodes the link itself.
     */
    val ttUrl: String? = null,
)

/** DNS extracted from subscription (if any) */
data class SubscriptionDns(
    // remoteDns detours THROUGH the tunnel (exits abroad), so Google DoH
    // stays fine there. directDns resolves outside the tunnel and must be
    // a survivor of the latest RKN purge — it comes from the DnsProviders
    // registry (single source of truth, 2026-07: Quad9 leads).
    val remoteDns: String = "https://8.8.8.8/dns-query",
    val directDns: String = com.vpn4tv.app.utils.DnsProviders.udpCandidates.first(),
)

object ProxyParser {
    /** The DNS servers of the key parsed last: its own when it is an Xray JSON that names some, else ours. */
    var lastDns = SubscriptionDns()

    /**
     * A DoH address the config takes as it is, with the usual port and path. The generator keeps the host alone, so
     * one on a port or path of its own never answered; ours, through the tunnel as well, does.
     */
    private val PLAIN_DOH = Regex("^https(?:\\+local)?://([^/:?#\\[\\]]+)(?::443)?(?:/(?:dns-query/?)?)?$")

    /**
     * The uTLS fingerprint names the core knows, lower case: the core's own
     * (common/tls/utls_client.go, uTLSClientHelloID) and Xray's pinned names
     * (xrayFingerprints there). A key whose fp is none of them would fail the
     * start of the whole profile with "unknown uTLS fingerprint", so it is left
     * out with a warning; another fingerprint is never put in its place.
     */
    internal val KNOWN_FINGERPRINTS: Set<String> = setOf(
        "", "chrome", "chrome_psk", "chrome_psk_shuffle", "chrome_padding_psk_shuffle", "chrome_pq", "chrome_pq_psk",
        "chrome133", "hellochrome_133", "firefox", "hellofirefox_148", "edge", "safari", "hellosafari_26_3",
        "360", "qq", "ios", "android", "random", "randomized",
        "hellofirefox_99", "hellofirefox_102", "hellofirefox_105", "hellofirefox_120",
        "hellochrome_83", "hellochrome_87", "hellochrome_96", "hellochrome_100", "hellochrome_102",
        "hellochrome_106_shuffle", "hellochrome_120", "hellochrome_131", "helloios_13", "helloios_14",
        "helloedge_85", "helloedge_106", "hellosafari_16_0", "hello360_11_0", "helloqq_11_1",
        "hellogolang", "hellorandomized", "hellorandomizedalpn", "hellorandomizednoalpn",
        "hellofirefox_auto", "hellofirefox_55", "hellofirefox_56", "hellofirefox_63", "hellofirefox_65",
        "hellochrome_auto", "hellochrome_58", "hellochrome_62", "hellochrome_70", "hellochrome_72",
        "helloios_auto", "helloios_11_1", "helloios_12_1", "helloandroid_11_okhttp", "helloedge_auto",
        "hellosafari_auto", "hello360_auto", "hello360_7_5", "helloqq_auto",
        "hellochrome_100_psk", "hellochrome_112_psk_shuf", "hellochrome_114_padding_psk_shuf",
        "hellochrome_115_pq", "hellochrome_115_pq_psk", "hellochrome_120_pq",
    )

    /** False for a proxy whose uTLS fingerprint the core does not know (see [KNOWN_FINGERPRINTS]). */
    /**
     * The flow for the core's VLESS, which takes "" and "xtls-rprx-vision" only. "xtls-rprx-vision-udp443" is Xray's
     * client-side form of the same Vision: Xray sends the server plain "xtls-rprx-vision" (proxy/vless/outbound:
     * Flow[:16]) and only stops rejecting UDP to port 443 (QUIC) inside the tunnel, which the core never rejects. Other
     * services' keys carry it (support chat 2026-11-17, ZapretVPN: «unsupported flow: xtls-rprx-vision-udp443»).
     * The xray bridge keeps the original: Xray knows it.
     */
    internal fun coreFlow(flow: String): String = if (flow == "xtls-rprx-vision-udp443") "xtls-rprx-vision" else flow

    internal fun knownFingerprint(proxy: ProxyConfig): Boolean {
        val fp = proxy.outbound.optJSONObject("tls")?.optJSONObject("utls")?.optString("fingerprint", "") ?: return true
        if (fp.lowercase() in KNOWN_FINGERPRINTS) return true
        android.util.Log.w("ProxyParser", "Skipping '${proxy.tag}': uTLS fingerprint '$fp' is not supported")
        return false
    }

    /**
     * A REALITY key the core and Xray take: the public key is 32 bytes in URL-safe base64 without padding (43
     * characters), the short id is hex of at most 8 bytes. The core refuses anything else when it sets the server
     * up, and a start is all or nothing: one such server left the whole key dead («initialize outbound[3]:
     * invalid public_key», report 3UAWQN, 2026-12-25: another provider's placeholder entry with an empty key).
     * A short id longer than 16 characters is worse than refused: the core writes it into 8 bytes.
     */
    internal fun usableRealityKey(publicKey: String, shortId: String): Boolean =
        publicKey.length == 43 && publicKey.all { it in BASE64_URL } && SHORT_ID.matches(shortId)

    private const val BASE64_URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val SHORT_ID = Regex("^([0-9a-fA-F]{2}){0,8}$")

    /**
     * The server's public key in Xray's REALITY settings. «password» is Xray's newer name for it and wins over
     * «publicKey», as in Xray itself (REALITYConfig.Build): other providers' configs carry either. 5.8.6 looked at
     * «publicKey» only, and its filter dropped xhttp servers that had worked.
     */
    internal fun xrayRealityPublicKey(settings: JSONObject): String =
        text(settings, "password").ifEmpty { text(settings, "publicKey") }

    /** The text under [name], empty for a missing one and for a JSON null: org.json's optString makes «null» of that. */
    private fun text(settings: JSONObject, name: String): String = if (settings.isNull(name)) "" else settings.optString(name)

    /** Whether [proxy]'s REALITY settings, its own or its Xray bridge's, are ones a start survives ([usableRealityKey]). */
    internal fun usableReality(proxy: ProxyConfig): Boolean {
        val own = proxy.outbound.optJSONObject("tls")?.optJSONObject("reality")?.takeIf { it.optBoolean("enabled") }
        // Xray lowers the case of «security», and refuses REALITY without settings.
        val bridged = proxy.xrayOutbound?.optJSONObject("streamSettings")
            ?.takeIf { it.optString("security").equals("reality", ignoreCase = true) }
            ?.let { it.optJSONObject("realitySettings") ?: JSONObject() }
        val usable = (own == null || usableRealityKey(own.optString("public_key"), own.optString("short_id"))) &&
            (bridged == null || usableRealityKey(xrayRealityPublicKey(bridged), text(bridged, "shortId")))
        if (!usable) android.util.Log.w("ProxyParser", "Skipping '${proxy.tag}': its REALITY key or short id is not one the core takes")
        return usable
    }

    fun parse(line: String): ProxyConfig? = parse0(line)?.let(::plainNames)?.takeIf { knownFingerprint(it) && usableReality(it) }

    /**
     * A server's name as DNS and TLS take it: a national one in its xn-- form, and without the characters nobody
     * sees. One seller hides a mark of the customer's in the address, 66 zero-width characters behind «.ru», and the
     * lookup of such a name finds nothing (report L6MX28, 2026-12-29); v2rayNG drops them the same way (IDN.toASCII
     * before it connects), so the key works there. A plain name, as nearly all are, comes back as it is.
     */
    internal fun asciiHost(name: String): String {
        if (name.all { it.code in 0x21..0x7e }) return name
        val seen = name.filter { Character.getType(it) != Character.FORMAT.toInt() }.trim()
        return try {
            java.net.IDN.toASCII(seen, java.net.IDN.ALLOW_UNASSIGNED)
        } catch (_: IllegalArgumentException) {
            seen
        }
    }

    /** Where a server's settings, the core's and Xray's, hold a name: the address, the name in TLS, the Host header. */
    private val NAME_FIELDS = setOf("server", "address", "server_name", "serverName", "host", "Host")

    /** [asciiHost] for every name in [proxy]; what its owner called it stays. A ready config of the core is not ours to change. */
    internal fun plainNames(proxy: ProxyConfig): ProxyConfig {
        if (proxy.type == "singbox") return proxy
        fun plain(value: Any?): Any? = when (value) {
            is String -> asciiHost(value)
            is org.json.JSONArray -> org.json.JSONArray((0 until value.length()).map { plain(value.get(it)) })
            else -> value
        }
        fun walk(node: Any?) {
            when (node) {
                is JSONObject -> for (key in node.keys().asSequence().toList()) {
                    val value = node.get(key)
                    if (key in NAME_FIELDS && (value is String || value is org.json.JSONArray)) node.put(key, plain(value)) else walk(value)
                }
                is org.json.JSONArray -> for (i in 0 until node.length()) walk(node.get(i))
            }
        }
        walk(proxy.outbound)
        walk(proxy.xrayOutbound)
        val server = asciiHost(proxy.server)
        if (server == proxy.server) return proxy
        // The bridges for Outline and AmneziaWG get their settings as text, the name among it.
        return proxy.copy(
            server = server,
            outlineUrl = proxy.outlineUrl?.replace(proxy.server, server),
            awgIni = proxy.awgIni?.replace(proxy.server, server),
        )
    }

    private fun parse0(line: String): ProxyConfig? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("//")) return null

        return when {
            trimmed.startsWith("vless://") -> parseVless(trimmed)
            trimmed.startsWith("vmess://") -> parseVmess(trimmed)
            trimmed.startsWith("hysteria2://") || trimmed.startsWith("hy2://") -> parseHysteria2(trimmed)
            trimmed.startsWith("trojan://") -> parseTrojan(trimmed)
            trimmed.startsWith("ss://") -> parseShadowsocks(trimmed)
            trimmed.startsWith("ssconf://") -> parseOutlineDynamicKey(trimmed)
            trimmed.startsWith("naive+https://") || trimmed.startsWith("naive+quic://") -> parseNaive(trimmed)
            trimmed.startsWith("wg://") -> parseWgUri(trimmed)
            // olcRTC is out of the build (2026-11-02): such a key is left out, the rest of the profile works.
            trimmed.startsWith("olcrtc://") -> {
                android.util.Log.w("ProxyParser", "Skipping an olcrtc:// key: olcRTC is not supported")
                null
            }
            trimmed.startsWith("tt://") -> parseTrustTunnel(trimmed)
            else -> null
        }
    }

    /**
     * olcrtc://<provider>?<transport>[<params>]@<room>#<key>$<comment>
     *
     * Only the comment is needed here, for the tag; the link goes to the
     * bridge whole. The room is a URL for Jitsi, so this is not a real URI and
     * the generic parser must stay away from it.
     */
    private fun parseOlcrtc(uri: String): ProxyConfig? {
        val body = uri.removePrefix("olcrtc://")
        val dollar = body.lastIndexOf('$')
        val comment = if (dollar >= 0) safeDecode(body.substring(dollar + 1)).trim() else ""
        val withoutComment = if (dollar >= 0) body.substring(0, dollar) else body
        val hash = withoutComment.lastIndexOf('#')
        val question = withoutComment.indexOf('?')
        val at = withoutComment.indexOf('@')
        if (question <= 0 || at < question || hash < at) return null
        val provider = withoutComment.substring(0, question).lowercase()
        val room = withoutComment.substring(at + 1, hash)
        val key = withoutComment.substring(hash + 1)
        if (room.isEmpty() || !Regex("^[0-9a-fA-F]{64}$").matches(key)) return null
        val server = try {
            java.net.URI(room).host ?: room
        } catch (_: Exception) {
            room
        }
        return ProxyConfig(
            tag = comment.ifEmpty { "olcRTC $provider" },
            type = "olcrtc",
            server = server,
            serverPort = 0,
            outbound = JSONObject(),
            olcrtcUrl = uri,
        )
    }

    /**
     * tt://?<base64url payload>. The payload is a binary structure only the
     * TrustTunnel library reads (DeepLink.decode); here we just keep the link
     * and give it a tag. The display name lives inside the payload, so the tag
     * is generic until the bridge decodes it.
     */
    /**
     * tt://?<base64url TLV>[#<label>] — the '?' is optional. The subscription
     * server may write a human label after '#'; only the part before it is the
     * key. Without a usable label a short fingerprint keeps several TrustTunnel
     * keys apart in the list.
     */
    private fun parseTrustTunnel(uri: String): ProxyConfig? {
        // The library needs Android 7. On Android 6 its refusal ended the whole start, and our keys carry such
        // servers for every device. (0: the unit tests, on the computer.)
        if (android.os.Build.VERSION.SDK_INT != 0 && !com.vpn4tv.app.trusttunnel.TrustTunnelBridge.isSupported) {
            android.util.Log.w("ProxyParser", "Skipping a TrustTunnel server: it needs Android 7.0 or newer")
            return null
        }
        val body = uri.removePrefix("tt://").removePrefix("?")
        val hash = body.indexOf('#')
        val payload = if (hash >= 0) body.substring(0, hash) else body
        if (payload.isEmpty() || !Regex("^[A-Za-z0-9_=-]+$").matches(payload)) return null
        val label = if (hash >= 0) decodeLabel(body.substring(hash + 1)) else ""
        return ProxyConfig(
            tag = label.ifEmpty { "TrustTunnel ${payload.takeLast(6)}" },
            type = "trusttunnel",
            server = "",
            serverPort = 0,
            outbound = JSONObject(),
            // The bridge's decoder wants the bare TLV link, without the label.
            ttUrl = "tt://?$payload",
        )
    }

    /**
     * A server's name from its link. Uri has decoded it once already and some providers encode it twice, so it is
     * decoded here too; a «%» that belongs to the name («NL 100%») makes that fail, and the name stays as it is:
     * the server used to be lost with it.
     */
    internal fun decodeName(name: String): String = try {
        URLDecoder.decode(name, "UTF-8")
    } catch (_: IllegalArgumentException) {
        name
    }

    /** A URL-encoded label, or "" if it is empty or does not decode. */
    private fun decodeLabel(fragment: String): String = try {
        java.net.URLDecoder.decode(fragment.replace("+", "%2B"), "UTF-8").trim()
    } catch (_: Exception) {
        ""
    }

    private fun safeDecode(value: String): String = try {
        java.net.URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    } catch (_: Exception) {
        value
    }

    /**
     * Outline dynamic access key. Nothing is fetched here: the URL travels into
     * the profile and is resolved before every connect, which is what makes a
     * rotated server reach the user.
     */
    private fun parseOutlineDynamicKey(uri: String): ProxyConfig? {
        val withoutFragment = uri.substringBefore('#')
        val httpsUrl = "https://" + withoutFragment.removePrefix("ssconf://")
        val host = try {
            java.net.URI(httpsUrl).host
        } catch (_: Exception) {
            null
        } ?: return null
        val tag = uri.substringAfter('#', "").let {
            if (it.isEmpty()) host else decodeName(it)
        }
        return ProxyConfig(
            tag = tag,
            type = "shadowsocks",
            server = host,
            serverPort = 0,
            outbound = JSONObject(),
            outlineDynamicUrl = httpsUrl,
        )
    }

    /**
     * Our own link: vpn4tv://<base64url>, optionally with a #name. The payload is
     * whatever the user would otherwise paste — a subscription URL, server links
     * or a config. Returns null when this is not our link or the payload decodes
     * to noise, so callers fall through to the normal handling.
     */
    fun decodeVpn4tvLink(content: String): String? {
        val trimmed = content.trim()
        if (!trimmed.startsWith("vpn4tv://", ignoreCase = true)) return null
        val payload = trimmed.removePrefix("vpn4tv://").substringBefore('#').trim()
        if (payload.isEmpty()) return null
        val decoded = try {
            String(
                android.util.Base64.decode(
                    payload,
                    android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP,
                ),
                Charsets.UTF_8,
            ).trim()
        } catch (_: Exception) {
            return null
        }
        // Base64 never fails loudly, so check the result is something usable.
        return if (decoded.contains("://") || decoded.startsWith("{")) decoded else null
    }

    fun parseSubscription(content: String): List<ProxyConfig> {
        // Not the servers of another provider's key parsed before this one in the same process.
        lastDns = SubscriptionDns()
        return parseSubscription0(content).map(::plainNames).filter { knownFingerprint(it) && usableReality(it) }
    }

    private fun parseSubscription0(content: String): List<ProxyConfig> {
        // Our own link carries the real payload; everything below works on that.
        val source = decodeVpn4tvLink(content) ?: content
        val trimmed = source.trim()

        // AmneziaVPN "vpn://..." format: base64url(4-byte header + zlib(JSON))
        // with nested containers[].awg.last_config carrying the real INI.
        val amneziaBody = when {
            trimmed.startsWith("vpn://") -> trimmed.removePrefix("vpn://")
            looksLikeAmneziaVpn(trimmed) -> trimmed
            else -> null
        }
        if (amneziaBody != null) {
            val results = parseAmneziaVpn(amneziaBody)
            if (results.isNotEmpty()) return results
        }

        // Detect wg-quick / AmneziaWG INI. Typical subs start with [Interface]
        // or include both [Interface] and [Peer] sections. We route the whole
        // file to the wireproxy bridge instead of parsing it line by line.
        if (looksLikeWgIni(trimmed)) {
            return parseWgIni(trimmed)?.let { listOf(it) } ?: emptyList()
        }

        // Detect JSON config (sing-box or Xray)
        if (trimmed.startsWith("{")) {
            try {
                val json = JSONObject(trimmed)
                if (json.has("outbounds")) {
                    // Check if sing-box format (has "inbounds" with "type":"tun")
                    val inbounds = json.optJSONArray("inbounds")
                    if (inbounds != null) {
                        for (i in 0 until inbounds.length()) {
                            if (inbounds.getJSONObject(i).optString("type") == "tun") {
                                // Native sing-box config — return special marker
                                return listOf(ProxyConfig(
                                    tag = "_singbox_passthrough_",
                                    type = "singbox",
                                    server = "",
                                    serverPort = 0,
                                    outbound = json // store entire config
                                ))
                            }
                        }
                    }
                    // Xray JSON config
                    return parseXrayConfig(json)
                }
            } catch (_: Exception) {}
        }

        // Try base64 decode first (some subs are base64-encoded)
        val decoded = tryBase64Decode(source) ?: source
        // One unparsable line must not cost the whole subscription.
        return decoded.lines().mapNotNull { line ->
            try {
                parse(line)
            } catch (e: Exception) {
                android.util.Log.w("ProxyParser", "Skipping an unparsable line: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
                null
            }
        }
    }

    /**
     * The body of a subscription for putting other servers beside it: a list in base64 is opened first. With a link after
     * it the whole text reads as links, and the list as one line that is none (2026-12-30).
     */
    fun plainList(body: String): String = tryBase64Decode(body) ?: body

    private fun tryBase64Decode(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.contains("://")) return null // already URI format
        return try {
            String(Base64.decode(trimmed, Base64.DEFAULT or Base64.NO_WRAP))
                .takeIf { it.contains("://") }
        } catch (_: Exception) { null }
    }

    // ─── VLESS ──────────────────────────────────────────────

    private fun parseVless(uri: String): ProxyConfig? {
        // vless://UUID@HOST:PORT?params#NAME
        val parsed = Uri.parse(uri)
        val uuid = parsed.userInfo ?: return null
        val host = parsed.host ?: return null
        val port = parsed.port.takeIf { it > 0 } ?: 443
        val name = decodeName(parsed.fragment ?: host)
        val params = parseQueryParams(parsed)

        val security = params["security"] ?: ""
        val sni = params["sni"] ?: host
        val flow = params["flow"] ?: ""
        val fp = params["fp"] ?: "chrome"
        val alpn = params["alpn"]?.split(",")
        val pbk = params["pbk"] ?: ""
        val sid = params["sid"] ?: ""
        val spx = params["spx"] ?: ""
        val transportType = params["type"] ?: "tcp"

        // xhttp/splithttp → route via xray bridge (sing-box doesn't support these)
        val supportedSingboxTransports = setOf("tcp", "raw", "ws", "websocket", "grpc", "http", "h2", "httpupgrade", "quic")
        if (transportType !in supportedSingboxTransports) {
            if (!com.vpn4tv.app.xray.XrayBridge.isSupported) {
                android.util.Log.w("ProxyParser", "Skipping vless '$name' (transport=$transportType, xray bridge not supported on API ${android.os.Build.VERSION.SDK_INT})")
                return null
            }
            android.util.Log.d("ProxyParser", "Routing vless '$name' via xray bridge (transport=$transportType)")
            val xrayOb = buildXrayVlessOutbound(name, uuid, host, port, security, sni, flow, fp, pbk, sid, spx, transportType, params)
            return ProxyConfig(
                tag = name,
                type = "vless",
                server = host,
                serverPort = port,
                outbound = JSONObject(),
                xrayOutbound = xrayOb,
            )
        }

        val outbound = JSONObject().apply {
            put("type", "vless")
            put("tag", name)
            put("server", host)
            put("server_port", port)
            put("uuid", uuid)
            if (flow.isNotEmpty()) put("flow", coreFlow(flow))
            put("packet_encoding", "xudp")

            // TLS
            if (security == "tls" || security == "reality") {
                put("tls", JSONObject().apply {
                    put("enabled", true)
                    put("server_name", sni)
                    if (alpn != null) put("alpn", alpn.toJsonArray())
                    if (security == "reality") {
                        put("reality", JSONObject().apply {
                            put("enabled", true)
                            put("public_key", pbk)
                            put("short_id", sid)
                        })
                    }
                    put("utls", JSONObject().apply {
                        put("enabled", true)
                        put("fingerprint", fp)
                    })
                })
            }

            // Transport
            putTransport(this, transportType, params)
        }

        return ProxyConfig(tag = name, type = "vless", server = host, serverPort = port, outbound = outbound)
    }

    // ─── HYSTERIA2 ──────────────────────────────────────────

    private fun parseHysteria2(uri: String): ProxyConfig? {
        // hysteria2://AUTH@HOST:PORT?params#NAME
        // hy2://AUTH@HOST:PORT?params#NAME
        // PORT may be a port-hopping list: HOST:8443,9443,20000-40000/?params
        val normalized = uri.replace("hy2://", "hysteria2://")
        val parsed = Uri.parse(normalized)
        val password = parsed.userInfo ?: return null
        val endpoint = parseHysteria2Endpoint(normalized) ?: return null
        val host = endpoint.host
        val name = decodeName(parsed.fragment ?: host)
        val params = parseQueryParams(parsed)

        val sni = params["sni"] ?: host
        val obfsType = params["obfs"] ?: ""
        val obfsPassword = params["obfs-password"] ?: ""
        val insecure = params["insecure"] == "1"

        val outbound = JSONObject().apply {
            put("type", "hysteria2")
            put("tag", name)
            put("server", host)
            putHysteria2Ports(this, endpoint)
            put("password", password)

            put("tls", JSONObject().apply {
                put("enabled", true)
                put("server_name", sni)
                if (insecure) put("insecure", true)
            })

            if (obfsType.isNotEmpty()) {
                put("obfs", JSONObject().apply {
                    put("type", obfsType)
                    put("password", obfsPassword)
                })
            }
        }

        return ProxyConfig(tag = name, type = "hysteria2", server = host, serverPort = endpoint.port, outbound = outbound)
    }

    /**
     * Host and port(s) of a hysteria2 link. [serverPorts] is set when the link
     * hops ports, in sing-box form ("20000:40000"); [port] is then the first
     * hop port, kept for ProxyConfig only.
     */
    internal data class Hysteria2Endpoint(
        val host: String,
        val port: Int,
        val serverPorts: List<String>? = null,
    )

    /**
     * HOST[:PORTS] of a hysteria2 link, read without android.net.Uri. Our
     * backend writes hy2-only keys with a port-hopping list
     * (host:8443,9443,20000-40000/?sni=…), which Uri cannot read: getPort()
     * is -1 and getHost() returns the list along with the host, so those keys
     * used to dial port 443, where nothing listens.
     *
     * PORTS is ENTRY[,ENTRY…], ENTRY a port or FIRST-LAST. One plain port stays
     * a single port; several entries or any range become server_ports, in link
     * order. No PORTS, or a broken one (empty entry, non-digit, FIRST > LAST,
     * outside 1..65535), gives 443 as before. An IPv6 host comes without its
     * brackets, as in parseHostPort.
     */
    internal fun parseHysteria2Endpoint(uri: String): Hysteria2Endpoint? {
        val rest = uri.substringAfter("://", "")
        // End the authority where android.net.Uri ends it, so the host is cut
        // at the same '@' as the password Uri reads.
        val end = rest.indexOfFirst { it == '/' || it == '\\' || it == '?' || it == '#' }
        val hostPorts = (if (end >= 0) rest.substring(0, end) else rest).substringAfterLast('@')
        val host: String
        val portSpec: String?
        if (hostPorts.startsWith("[")) {
            val close = hostPorts.indexOf(']')
            if (close < 0) return null
            host = hostPorts.substring(1, close)
            portSpec = hostPorts.substring(close + 1).takeIf { it.startsWith(":") }?.substring(1)
        } else {
            // One ':' separates host and ports. More than one without brackets is
            // an IPv6 address with no port (RFC 3986 brackets a v6 host that has
            // one), so 2001:db8::abcd stays whole.
            val colon = hostPorts.lastIndexOf(':')
            val splits = colon >= 0 && hostPorts.indexOf(':') == colon
            host = if (splits) hostPorts.substring(0, colon) else hostPorts
            portSpec = if (splits) hostPorts.substring(colon + 1) else null
        }
        if (host.isEmpty()) return null
        val fallback = Hysteria2Endpoint(host, 443)

        val entries = portSpec?.split(',') ?: return fallback
        val entryRe = Regex("([0-9]+)(?:-([0-9]+))?")
        val ranges = entries.map { entry ->
            val match = entryRe.matchEntire(entry) ?: return fallback
            val first = match.groupValues[1].toIntOrNull() ?: return fallback
            val last = match.groupValues[2].ifEmpty { match.groupValues[1] }.toIntOrNull() ?: return fallback
            if (first < 1 || last > 65535 || first > last) return fallback
            first to last
        }
        if (entries.size == 1 && '-' !in entries[0]) return Hysteria2Endpoint(host, ranges[0].first)
        return Hysteria2Endpoint(host, ranges[0].first, ranges.map { (first, last) -> "$first:$last" })
    }

    /**
     * server_port for one port; server_ports and hop_interval for a hopping
     * list, the shape the backend's health check dials. sing-box ignores
     * server_port next to server_ports, so it is left out.
     */
    internal fun putHysteria2Ports(outbound: JSONObject, endpoint: Hysteria2Endpoint) {
        val serverPorts = endpoint.serverPorts
        if (serverPorts == null) {
            outbound.put("server_port", endpoint.port)
        } else {
            outbound.put("server_ports", serverPorts.toJsonArray())
            outbound.put("hop_interval", "30s")
        }
    }

    // ─── TROJAN ─────────────────────────────────────────────

    private fun parseTrojan(uri: String): ProxyConfig? {
        // trojan://PASSWORD@HOST:PORT?params#NAME
        val parsed = Uri.parse(uri)
        val password = parsed.userInfo ?: return null
        val host = parsed.host ?: return null
        val port = parsed.port.takeIf { it > 0 } ?: 443
        val name = decodeName(parsed.fragment ?: host)
        val params = parseQueryParams(parsed)

        val security = params["security"] ?: "tls"
        val sni = params["sni"] ?: host
        val fp = params["fp"] ?: ""
        val alpn = params["alpn"]?.split(",")
        val transportType = params["type"] ?: "tcp"

        val outbound = JSONObject().apply {
            put("type", "trojan")
            put("tag", name)
            put("server", host)
            put("server_port", port)
            put("password", password)

            if (security != "none") {
                put("tls", JSONObject().apply {
                    put("enabled", true)
                    put("server_name", sni)
                    if (alpn != null) put("alpn", alpn.toJsonArray())
                    if (fp.isNotEmpty()) {
                        put("utls", JSONObject().apply {
                            put("enabled", true)
                            put("fingerprint", fp)
                        })
                    }
                })
            }

            putTransport(this, transportType, params)
        }

        return ProxyConfig(tag = name, type = "trojan", server = host, serverPort = port, outbound = outbound)
    }

    // ─── NAIVEPROXY ─────────────────────────────────────────

    /**
     * NaiveProxy: naive+https://USER:PASS@DOMAIN:PORT#remark (or naive+quic://
     * for the HTTP/3 variant), with userinfo and remark URL-escaped. Maps to
     * the sing-box naive outbound — compiled into our libbox via the
     * with_naive_outbound tag. Always TLS (naive is HTTP/2 or HTTP/3 over TLS
     * by definition).
     */
    private fun parseNaive(uri: String): ProxyConfig? {
        val isQuic = uri.startsWith("naive+quic://")
        // Uri.parse doesn't handle the "naive+https" scheme cleanly; strip the
        // naive+ prefix so the rest parses as a normal https/quic URL.
        val normalized = uri.removePrefix("naive+")
        val parsed = Uri.parse(normalized)
        val host = parsed.host ?: return null
        val port = parsed.port.takeIf { it > 0 } ?: 443
        // Uri.getFragment() already URI-decodes the remark (and keeps a literal
        // '+' as '+', unlike URLDecoder). Use it as-is — no second decode.
        val name = parsed.fragment ?: host

        // Split user:password on the ENCODED userinfo: a ':' inside the
        // password is escaped as %3A there, so the first raw ':' is always the
        // real separator. Then Uri.decode each half (proper URI percent-decode,
        // not URLDecoder — the latter wrongly turns '+' into a space).
        val encodedUserInfo = parsed.encodedUserInfo ?: return null
        val sep = encodedUserInfo.indexOf(':')
        if (sep < 0) return null
        val username = Uri.decode(encodedUserInfo.substring(0, sep))
        val password = Uri.decode(encodedUserInfo.substring(sep + 1))
        // naive authenticates against a real CDN; an empty credential pair
        // imports fine but fails at connect with an opaque 407. Reject at
        // parse time so the user sees "no servers found" instead.
        if (username.isEmpty() || password.isEmpty()) return null
        val params = parseQueryParams(parsed)
        val sni = params["sni"] ?: host

        val outbound = JSONObject().apply {
            put("type", "naive")
            put("tag", name)
            put("server", host)
            put("server_port", port)
            put("username", username)
            put("password", password)
            if (isQuic) put("quic", true)
            // UDP inside the server's own connection, where the link says the server takes it (uot=2, the version of
            // sing-box's protocol). Without a word naive carries TCP only (ConfigGenerator.carriesUdp).
            params["uot"]?.toIntOrNull()?.takeIf { it in 1..2 }?.let { version ->
                put("udp_over_tcp", JSONObject().put("enabled", true).put("version", version))
            }
            // No alpn: the naive outbound sets its own (h2/h3) and HARD-REJECTS
            // a user-supplied tls.alpn ("alpn is not supported on naive
            // outbound"), which would brick the profile at connect. Same for
            // insecure/utls/reality — we never emit them here.
            put("tls", JSONObject().apply {
                put("enabled", true)
                put("server_name", sni)
            })
        }

        return ProxyConfig(tag = name, type = "naive", server = host, serverPort = port, outbound = outbound)
    }

    // ─── SHADOWSOCKS ────────────────────────────────────────

    private fun parseShadowsocks(uri: String): ProxyConfig? {
        // ss://BASE64(method:password)@HOST:PORT#NAME
        // or ss://BASE64(method:password@HOST:PORT)#NAME (SIP002)
        val withoutScheme = uri.removePrefix("ss://")
        val fragmentIdx = withoutScheme.lastIndexOf('#')
        val name = if (fragmentIdx >= 0) {
            decodeName(withoutScheme.substring(fragmentIdx + 1))
        } else ""
        val mainPart = if (fragmentIdx >= 0) withoutScheme.substring(0, fragmentIdx) else withoutScheme

        val atIdx = mainPart.lastIndexOf('@')
        val method: String
        val password: String
        val host: String
        val port: Int
        // SIP002 query params after host:port (e.g. ?prefix=...&outline=1)
        var ssParams: Map<String, String> = emptyMap()

        if (atIdx >= 0) {
            // method:password@host:port or base64@host:port
            val userInfo = mainPart.substring(0, atIdx)
            var serverPart = mainPart.substring(atIdx + 1)

            // Extract SIP002 query string (?key=val&...). Strip optional leading '/'.
            val qIdx = serverPart.indexOf('?')
            if (qIdx >= 0) {
                val query = serverPart.substring(qIdx + 1)
                serverPart = serverPart.substring(0, qIdx).trimEnd('/')
                ssParams = query.split('&').mapNotNull {
                    val eq = it.indexOf('=')
                    if (eq < 0) null
                    else URLDecoder.decode(it.substring(0, eq), "UTF-8") to
                         URLDecoder.decode(it.substring(eq + 1), "UTF-8")
                }.toMap()
            }

            val decoded = tryBase64DecodeString(userInfo) ?: userInfo
            val colonIdx = decoded.indexOf(':')
            if (colonIdx < 0) return null
            method = decoded.substring(0, colonIdx)
            password = decoded.substring(colonIdx + 1)
            val (h, p) = parseHostPort(serverPart) ?: return null
            host = h; port = p
        } else {
            // Entire part is base64
            val decoded = tryBase64DecodeString(mainPart) ?: return null
            val atIdx2 = decoded.lastIndexOf('@')
            if (atIdx2 < 0) return null
            val colonIdx = decoded.indexOf(':')
            if (colonIdx < 0) return null
            method = decoded.substring(0, colonIdx)
            password = decoded.substring(colonIdx + 1, atIdx2)
            val (h, p) = parseHostPort(decoded.substring(atIdx2 + 1)) ?: return null
            host = h; port = p
        }

        val tag = name.ifEmpty { host }

        // Outline-style Shadowsocks (SIP002 ?prefix= or Outline marker ?outline=1)
        // is not supported by sing-box or xray-core. Route through the embedded
        // outline-sdk bridge in libbox, which applies prefix obfuscation.
        val isOutline = !ssParams["prefix"].isNullOrEmpty() || ssParams["outline"] == "1"
        if (isOutline) {
            android.util.Log.d("ProxyParser", "Routing SS '$tag' via outline bridge (prefix=${ssParams["prefix"] != null}, outline=${ssParams["outline"]})")
            return ProxyConfig(
                tag = tag,
                type = "shadowsocks",
                server = host,
                serverPort = port,
                outbound = JSONObject(), // placeholder, replaced in ConfigGenerator
                outlineUrl = uri,
            )
        }

        val outbound = JSONObject().apply {
            put("type", "shadowsocks")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("method", method)
            put("password", password)
        }

        return ProxyConfig(tag = tag, type = "shadowsocks", server = host, serverPort = port, outbound = outbound)
    }

    // ─── VMESS ───────────────────────────────────────────────

    private fun parseVmess(uri: String): ProxyConfig? {
        // vmess://BASE64_JSON
        val encoded = uri.removePrefix("vmess://")
        val json = try {
            JSONObject(String(Base64.decode(encoded, Base64.DEFAULT or Base64.NO_WRAP)))
        } catch (_: Exception) {
            try {
                JSONObject(String(Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP)))
            } catch (_: Exception) { return null }
        }

        val host = json.optString("add", "")
        val port = json.optString("port", "443").toIntOrNull() ?: 443
        val uuid = json.optString("id", "")
        val name = json.optString("ps", host)
        val aid = json.optString("aid", "0").toIntOrNull() ?: 0
        val security = json.optString("scy", "auto")
        val net = json.optString("net", "tcp")
        val tls = json.optString("tls", "")
        val sni = json.optString("sni", host)
        val fp = json.optString("fp", "")
        val alpn = json.optString("alpn", "")
        val path = json.optString("path", "")
        val headerHost = json.optString("host", "")

        if (host.isEmpty() || uuid.isEmpty()) return null

        val outbound = JSONObject().apply {
            put("type", "vmess")
            put("tag", name)
            put("server", host)
            put("server_port", port)
            put("uuid", uuid)
            put("security", security)
            put("alter_id", aid)

            // TLS
            if (tls == "tls") {
                put("tls", JSONObject().apply {
                    put("enabled", true)
                    put("server_name", sni)
                    if (alpn.isNotEmpty()) put("alpn", alpn.split(",").toJsonArray())
                    if (fp.isNotEmpty()) {
                        put("utls", JSONObject().apply {
                            put("enabled", true)
                            put("fingerprint", fp)
                        })
                    }
                })
            }

            // Transport
            val params = mutableMapOf<String, String>()
            if (path.isNotEmpty()) params["path"] = path
            if (headerHost.isNotEmpty()) params["host"] = headerHost
            json.optString("type", "").takeIf { it.isNotEmpty() && it != "none" }?.let {
                params["headerType"] = it
            }
            putTransport(this, net, params)
        }

        return ProxyConfig(tag = name, type = "vmess", server = host, serverPort = port, outbound = outbound)
    }

    // ─── XRAY JSON CONFIG ────────────────────────────────────

    // ─── AMNEZIAVPN vpn:// ───────────────────────────────────

    /** AmneziaVPN payload: base64url-decodable, first 4 bytes a length header,
     *  remainder zlib-compressed JSON. Cheap pre-check. */
    private fun looksLikeAmneziaVpn(text: String): Boolean {
        if (text.contains("://")) return false
        if (text.length < 50) return false
        // base64url alphabet only
        if (!text.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '=' }) return false
        return text.startsWith("AAA") // 4-byte length header ~always starts with 00 00
    }

    /** Decodes an AmneziaVPN payload and returns a ProxyConfig whose awgIni
     *  field is the wg-quick INI embedded in containers[0].awg.last_config.config.
     *  Substitutes placeholder DNS tokens with the top-level dns1/dns2. */
    private fun parseAmneziaVpn(body: String): List<ProxyConfig> {
        return try {
            // Normalize URL-safe alphabet to standard so Android Base64.DEFAULT
            // (which is more forgiving about padding) can decode it cleanly.
            val normalized = body.replace('-', '+').replace('_', '/')
            val bytes = Base64.decode(normalized, Base64.DEFAULT or Base64.NO_WRAP)
            if (bytes.size < 5) return emptyList()
            // 4-byte big-endian length header, then zlib-compressed JSON.
            val expectedLen = ((bytes[0].toInt() and 0xff) shl 24) or
                ((bytes[1].toInt() and 0xff) shl 16) or
                ((bytes[2].toInt() and 0xff) shl 8) or
                (bytes[3].toInt() and 0xff)
            // Cap at 16 MB. Real Amnezia configs are <1 MB; a multi-GB header
            // means the body was non-Amnezia (HTML error page from a broken
            // subscription, random binary, etc.) — preallocating that buffer
            // OOMs on TV with 1-2 GB RAM (vc50318 cluster, TCL G07_4K_GB_NF).
            val MAX_AMNEZIA_PAYLOAD = 16 * 1024 * 1024
            if (expectedLen <= 0 || expectedLen > MAX_AMNEZIA_PAYLOAD) {
                android.util.Log.w("ProxyParser", "parseAmneziaVpn: rejecting absurd expectedLen=$expectedLen — body is not a valid Amnezia config")
                return emptyList()
            }
            val inflater = java.util.zip.Inflater()
            inflater.setInput(bytes, 4, bytes.size - 4)
            val out = ByteArray(maxOf(expectedLen, 8192))
            val produced = inflater.inflate(out)
            inflater.end()
            val payload = out.copyOf(produced)
            val root = JSONObject(String(payload, Charsets.UTF_8))
            val dns1 = root.optString("dns1", com.vpn4tv.app.utils.DnsProviders.udpCandidates[0])
            val dns2 = root.optString("dns2", com.vpn4tv.app.utils.DnsProviders.udpCandidates[1])
            val description = root.optString("description", root.optString("hostName", "AmneziaVPN"))
            val containers = root.optJSONArray("containers") ?: return emptyList()
            if (containers.length() == 0) return emptyList()
            // Iterate containers and pick the first one we can handle.
            // Prefer wg-family (awg/wg) with embedded last_config INI, then
            // amnezia-xray with an embedded Xray JSON config. Many files
            // list openvpn-cloak first (unsupported) and awg/xray second,
            // so we can't assume index 0 is the right one.
            for (i in 0 until containers.length()) {
                val container = containers.getJSONObject(i)
                val wgPayload = container.optJSONObject("awg")
                    ?: container.optJSONObject("wg")
                    ?: continue
                val lastConfigRaw = wgPayload.optString("last_config")
                if (lastConfigRaw.isNullOrBlank()) continue
                val lastConfig = try { JSONObject(lastConfigRaw) } catch (_: Exception) { continue }
                var ini = lastConfig.optString("config")
                if (ini.isNullOrBlank()) continue
                ini = ini.replace("\$PRIMARY_DNS", dns1).replace("\$SECONDARY_DNS", dns2)
                val inscribed = "# $description\n$ini"
                return parseWgIni(inscribed)?.let { listOf(it) } ?: emptyList()
            }
            // Fallback: amnezia-xray container carries a full Xray JSON
            // config in last_config. Hand it to parseXrayConfig which knows
            // how to extract vless-reality / vmess / etc. outbounds.
            for (i in 0 until containers.length()) {
                val container = containers.getJSONObject(i)
                val xrayPayload = container.optJSONObject("xray") ?: continue
                val lastConfigRaw = xrayPayload.optString("last_config")
                if (lastConfigRaw.isNullOrBlank()) continue
                val xrayJson = try { JSONObject(lastConfigRaw) } catch (_: Exception) { continue }
                val results = parseXrayConfig(xrayJson)
                if (results.isNotEmpty()) {
                    android.util.Log.d("ProxyParser", "AmneziaVPN: routed via amnezia-xray container ($description)")
                    // Use the file's description as the proxy tag so the
                    // imported profile name is human-readable instead of "vless".
                    return if (description.isNotBlank()) {
                        results.mapIndexed { idx, p ->
                            p.copy(tag = if (idx == 0) description else "$description ${idx + 1}")
                        }
                    } else results
                }
            }
            android.util.Log.w("ProxyParser", "AmneziaVPN: no supported container (wg/awg/xray with last_config)")
            return emptyList()
        } catch (e: Exception) {
            android.util.Log.w("ProxyParser", "AmneziaVPN decode failed: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
            emptyList()
        }
    }

    // ─── AMNEZIAWG ──────────────────────────────────────────

    /**
     * Detects a wg-quick / AmneziaWG INI. We require `[Interface]` and a
     * PrivateKey line so random files with a bracketed section header don't
     * get misrouted here.
     */
    private fun looksLikeWgIni(text: String): Boolean {
        if (!text.contains("[Interface]", ignoreCase = true)) return false
        if (!text.contains("PrivateKey", ignoreCase = true)) return false
        // Either a [Peer] section or at least one PublicKey line is required
        // for the wireproxy parser to accept the config.
        return text.contains("[Peer]", ignoreCase = true) ||
            text.contains("PublicKey", ignoreCase = true)
    }

    /**
     * Parses a wg-quick INI into a single ProxyConfig whose [awgIni] field
     * holds the original text. ConfigGenerator wires it up to the wireproxy
     * bridge. We extract just the server/port and a display tag; everything
     * else (keys, AWG obfuscation params) is parsed on the Go side.
     */
    private fun parseWgIni(ini: String): ProxyConfig? {
        val endpointRegex = Regex("(?im)^\\s*Endpoint\\s*=\\s*(\\S+?):(\\d+)\\s*$")
        val endpointMatch = endpointRegex.find(ini) ?: run {
            android.util.Log.w("ProxyParser", "WG INI has no Endpoint line")
            return null
        }
        val server = endpointMatch.groupValues[1]
        val port = endpointMatch.groupValues[2].toIntOrNull() ?: return null

        // Display name: # comment above [Interface], or the server host
        val nameRegex = Regex("(?im)^\\s*#\\s*(.+?)\\s*$")
        val name = nameRegex.find(ini)?.groupValues?.get(1)?.take(64) ?: server

        android.util.Log.d("ProxyParser", "Routing WG '$name' via wireproxy bridge")
        return ProxyConfig(
            tag = name,
            type = "wireguard",
            server = server,
            serverPort = port,
            outbound = JSONObject(), // placeholder, replaced in ConfigGenerator
            awgIni = ini,
        )
    }

    /**
     * Parses the `wg://host:port?...` URI format that the current vpn4tv bot
     * produces when it receives a WireGuard or AmneziaWG config. The bot flattens
     * AmneziaVPN's JSON and re-encodes it as query params: `private_key`,
     * `peer_public_key`, `server`, `server_port`, `mtu`, `fake_packets`,
     * `fake_packets_size`, `awg_jc`, `awg_h1..h4`, `pre_shared_key`, etc.
     *
     * We synthesise a wg-quick INI from those params and feed it to the same
     * wireproxy bridge that handles raw INI / vpn:// payloads. The bot's
     * behaviour will change post-rollout to forward vpn:// verbatim, but
     * until then this parser is how AWG profiles arrive on the client.
     */
    private fun parseWgUri(uri: String): ProxyConfig? {
        return try {
            val parsed = Uri.parse(uri)
            val host = parsed.host ?: return null
            val port = parsed.port.takeIf { it > 0 } ?: 443
            val name = decodeName(parsed.fragment ?: host)
            val p = parseQueryParams(parsed)

            val privateKey = p["private_key"] ?: return null
            val peerPub = p["peer_public_key"] ?: return null
            val localAddr = p["local_address"] ?: "10.0.0.2/32"
            val mtu = p["mtu"] ?: "1420"
            val psk = p["pre_shared_key"]
            val serverHost = p["server"] ?: host
            val serverPort = p["server_port"]?.toIntOrNull() ?: port

            // AWG obfuscation fields — all optional. Bot generates them for
            // AmneziaWG configs and omits them for plain WireGuard.
            val jc = p["awg_jc"]
            val h1 = p["awg_h1"]
            val h2 = p["awg_h2"]
            val h3 = p["awg_h3"]
            val h4 = p["awg_h4"]
            // fake_packets comes as "min-max", the amnezia INI wants Jmin/Jmax.
            val (jmin, jmax) = p["fake_packets"]?.split("-")?.let {
                if (it.size == 2) it[0] to it[1] else null to null
            } ?: (null to null)
            // fake_packets_size as "s1-s2" → S1/S2.
            val (s1, s2) = p["fake_packets_size"]?.split("-")?.let {
                if (it.size == 2) it[0] to it[1] else null to null
            } ?: (null to null)

            val sb = StringBuilder()
            sb.append("# ").append(name).append('\n')
            sb.append("[Interface]\n")
            sb.append("PrivateKey = ").append(privateKey).append('\n')
            sb.append("Address = ").append(localAddr).append('\n')
            // netstack uses the DNS list as its internal resolver — without
            // it any domain passed to DialContext fails with
            // "cannot marshal DNS message". The bot's wg:// URI format
            // doesn't carry DNS fields, so default to Cloudflare (queries
            // will actually travel through the tunnel).
            sb.append("DNS = 8.8.8.8, 8.8.4.4\n")
            sb.append("MTU = ").append(mtu).append('\n')
            if (jc != null) sb.append("Jc = ").append(jc).append('\n')
            if (jmin != null) sb.append("Jmin = ").append(jmin).append('\n')
            if (jmax != null) sb.append("Jmax = ").append(jmax).append('\n')
            if (s1 != null) sb.append("S1 = ").append(s1).append('\n')
            if (s2 != null) sb.append("S2 = ").append(s2).append('\n')
            if (h1 != null) sb.append("H1 = ").append(h1).append('\n')
            if (h2 != null) sb.append("H2 = ").append(h2).append('\n')
            if (h3 != null) sb.append("H3 = ").append(h3).append('\n')
            if (h4 != null) sb.append("H4 = ").append(h4).append('\n')
            sb.append("\n[Peer]\n")
            sb.append("PublicKey = ").append(peerPub).append('\n')
            if (!psk.isNullOrEmpty()) sb.append("PresharedKey = ").append(psk).append('\n')
            sb.append("AllowedIPs = 0.0.0.0/0, ::/0\n")
            sb.append("Endpoint = ").append(serverHost).append(':').append(serverPort).append('\n')
            sb.append("PersistentKeepalive = 25\n")

            android.util.Log.d(
                "ProxyParser",
                "Routing WG URI '$name' via wireproxy bridge (awg=${jc != null})",
            )
            ProxyConfig(
                tag = name,
                type = "wireguard",
                server = serverHost,
                serverPort = serverPort,
                outbound = JSONObject(),
                awgIni = sb.toString(),
            )
        } catch (e: Exception) {
            android.util.Log.w("ProxyParser", "wg:// URI parse failed: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
            null
        }
    }

    private fun parseXrayConfig(config: JSONObject): List<ProxyConfig> {
        val outbounds = config.optJSONArray("outbounds") ?: return emptyList()
        val results = mutableListOf<ProxyConfig>()

        // Extract DNS from Xray config
        val dnsConfig = config.optJSONObject("dns")
        if (dnsConfig != null) {
            val servers = dnsConfig.optJSONArray("servers")
            if (servers != null && servers.length() > 0) {
                var remoteDns = "https://8.8.8.8/dns-query"  // via tunnel — Google OK abroad
                // outside tunnel — registry's top survivor (2026-07: Quad9)
                var directDns = com.vpn4tv.app.utils.DnsProviders.udpCandidates.first()
                for (i in 0 until servers.length()) {
                    val host = PLAIN_DOH.find(servers.optString(i, ""))?.groupValues?.get(1) ?: continue
                    remoteDns = "https://$host/dns-query"
                    break
                }
                // Find a plain IP for direct DNS
                for (i in 0 until servers.length()) {
                    val server = servers.optString(i, "")
                    if (server.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+"))) {
                        directDns = server
                        break
                    }
                }
                lastDns = SubscriptionDns(remoteDns, directDns)
            }
        }

        // Transports supported by sing-box (xhttp is Xray-only)
        val supportedTransports = setOf("tcp", "raw", "ws", "websocket", "grpc", "http", "h2", "httpupgrade", "quic")

        for (i in 0 until outbounds.length()) {
            val ob = outbounds.getJSONObject(i)
            val protocol = ob.optString("protocol")
            val tag = ob.optString("tag", protocol)
            val settings = ob.optJSONObject("settings") ?: continue
            val stream = ob.optJSONObject("streamSettings")

            // Outbounds with unsupported transports (xhttp, splithttp) go through
            // the xray bridge instead of being skipped — but only on Android 7.0+
            // since libv2ray.aar requires API 24. On API 23 we skip them.
            if (stream != null) {
                val network = stream.optString("network", "tcp")
                if (network !in supportedTransports) {
                    if (!com.vpn4tv.app.xray.XrayBridge.isSupported) {
                        android.util.Log.w("ProxyParser", "Skipping outbound '$tag' (transport=$network, xray bridge not supported on API ${android.os.Build.VERSION.SDK_INT})")
                        continue
                    }
                    android.util.Log.d("ProxyParser", "Routing outbound '$tag' via xray bridge (transport=$network)")
                    val server = extractXrayServer(ob) ?: continue
                    val port = extractXrayPort(ob)
                    // xray builds the request URL from server+port+path and crashes
                    // (nil-deref in splithttp.FillStreamRequest) when http.NewRequest
                    // rejects it — an upstream xray bug (the NewRequest error is
                    // swallowed) triggered by a malformed URL from an imported
                    // subscription. Field dumps showed 10× this crash. Reject the
                    // proxy here instead of feeding xray a URL it can't parse.
                    val xhttpPath = stream.optJSONObject("xhttpSettings")?.optString("path") ?: ""
                    if (!isXrayUrlSafe(server, xhttpPath)) {
                        android.util.Log.w("ProxyParser", "Skipping outbound '$tag': malformed xhttp URL (server or path)")
                        continue
                    }
                    results.add(ProxyConfig(
                        tag = tag,
                        type = protocol,
                        server = server,
                        serverPort = port,
                        outbound = JSONObject(), // placeholder, replaced in ConfigGenerator
                        xrayOutbound = JSONObject(ob.toString()),
                    ))
                    continue
                }
            }

            when (protocol) {
                "vless", "vmess" -> {
                    val vnext = settings.optJSONArray("vnext")?.optJSONObject(0) ?: continue
                    val server = vnext.optString("address")
                    val port = vnext.optInt("port", 443)
                    val user = vnext.optJSONArray("users")?.optJSONObject(0) ?: continue
                    val uuid = user.optString("id")
                    val flow = user.optString("flow", "")

                    val singboxOb = JSONObject().apply {
                        put("type", protocol)
                        put("tag", tag)
                        put("server", server)
                        put("server_port", port)
                        if (protocol == "vless") {
                            put("uuid", uuid)
                            if (flow.isNotEmpty()) put("flow", coreFlow(flow))
                            put("packet_encoding", "xudp")
                        } else {
                            put("uuid", uuid)
                            put("security", user.optString("security", "auto"))
                            put("alter_id", user.optInt("alterId", 0))
                        }

                        // TLS / Reality
                        if (stream != null) {
                            putXrayTls(this, stream)
                            putXrayTransport(this, stream)
                        }
                    }
                    results.add(ProxyConfig(tag, protocol, server, port, singboxOb))
                }
                "trojan" -> {
                    val servers = settings.optJSONArray("servers")?.optJSONObject(0) ?: continue
                    val server = servers.optString("address")
                    val port = servers.optInt("port", 443)
                    val password = servers.optString("password")

                    val singboxOb = JSONObject().apply {
                        put("type", "trojan")
                        put("tag", tag)
                        put("server", server)
                        put("server_port", port)
                        put("password", password)
                        if (stream != null) {
                            putXrayTls(this, stream)
                            putXrayTransport(this, stream)
                        }
                    }
                    results.add(ProxyConfig(tag, "trojan", server, port, singboxOb))
                }
                "shadowsocks" -> {
                    val servers = settings.optJSONArray("servers")?.optJSONObject(0) ?: continue
                    val server = servers.optString("address")
                    val port = servers.optInt("port", 443)
                    val method = servers.optString("method")
                    val password = servers.optString("password")

                    val singboxOb = JSONObject().apply {
                        put("type", "shadowsocks")
                        put("tag", tag)
                        put("server", server)
                        put("server_port", port)
                        put("method", method)
                        put("password", password)
                    }
                    results.add(ProxyConfig(tag, "shadowsocks", server, port, singboxOb))
                }
            }
        }
        return results
    }

    /**
     * Build an Xray-format vless outbound for use by the xray bridge.
     * Used when a vless URI declares an unsupported sing-box transport
     * (e.g. xhttp/splithttp). Mirrors the JSON structure xray-core expects.
     */
    private fun buildXrayVlessOutbound(
        tag: String, uuid: String, host: String, port: Int,
        security: String, sni: String, flow: String, fp: String,
        pbk: String, sid: String, spx: String, transportType: String,
        params: Map<String, String>,
    ): JSONObject = JSONObject().apply {
        put("tag", tag)
        put("protocol", "vless")
        put("settings", JSONObject().apply {
            put("vnext", org.json.JSONArray().apply {
                put(JSONObject().apply {
                    put("address", host)
                    put("port", port)
                    put("users", org.json.JSONArray().apply {
                        put(JSONObject().apply {
                            put("id", uuid)
                            put("encryption", "none")
                            if (flow.isNotEmpty()) put("flow", flow)
                        })
                    })
                })
            })
        })
        put("streamSettings", JSONObject().apply {
            put("network", transportType)
            if (security == "tls") {
                put("security", "tls")
                put("tlsSettings", JSONObject().apply {
                    put("serverName", sni)
                    put("fingerprint", fp)
                })
            } else if (security == "reality") {
                put("security", "reality")
                put("realitySettings", JSONObject().apply {
                    put("serverName", sni)
                    put("fingerprint", fp)
                    put("publicKey", pbk)
                    put("shortId", sid)
                    if (spx.isNotEmpty()) put("spiderX", spx)
                })
            }
            // xhttp / splithttp settings (params: path, host, mode)
            when (transportType) {
                "xhttp", "splithttp" -> {
                    put("xhttpSettings", JSONObject().apply {
                        params["path"]?.let { put("path", it) }
                        params["host"]?.let { put("host", it) }
                        params["mode"]?.let { put("mode", it) }
                        // `extra` carries the rest of the transport settings — xmux
                        // above all, which decides how many connections the client
                        // multiplexes over. xray-core unmarshals it into the
                        // transport config itself and re-applies host/path/mode, so
                        // it is passed through as an object. Dropping it, as we used
                        // to, silently ignored the provider's tuning.
                        params["extra"]?.let { raw ->
                            try { put("extra", JSONObject(raw)) }
                            catch (_: Exception) {
                                android.util.Log.w("ProxyParser", "xhttp: ignoring malformed extra")
                            }
                        }
                    })
                }
            }
        })
    }

    /**
     * Extract remote server host from an Xray outbound, for display and
     * for the sing-box-to-xray shim. Returns null if the structure
     * is unexpected.
     */
    private fun extractXrayServer(ob: JSONObject): String? {
        val settings = ob.optJSONObject("settings") ?: return null
        // vless/vmess → settings.vnext[0].address
        settings.optJSONArray("vnext")?.optJSONObject(0)?.let {
            return it.optString("address").ifEmpty { null }
        }
        // trojan/shadowsocks → settings.servers[0].address
        settings.optJSONArray("servers")?.optJSONObject(0)?.let {
            return it.optString("address").ifEmpty { null }
        }
        return null
    }

    private fun extractXrayPort(ob: JSONObject): Int {
        val settings = ob.optJSONObject("settings") ?: return 443
        settings.optJSONArray("vnext")?.optJSONObject(0)?.let { return it.optInt("port", 443) }
        settings.optJSONArray("servers")?.optJSONObject(0)?.let { return it.optInt("port", 443) }
        return 443
    }

    /**
     * Guard against the xray splithttp/xhttp crash: xray-core's OpenStream
     * ignores the error from http.NewRequestWithContext, so a server host or
     * xhttp path that makes Go's url.Parse fail (control chars 0x00-0x1f/0x7f or
     * whitespace in the URL) yields a nil *http.Request and a nil-deref in
     * FillStreamRequest. Mirror what url.Parse rejects so we never hand xray an
     * unparseable URL; require a non-blank host and an absolute path.
     */
    private fun isXrayUrlSafe(host: String, path: String): Boolean {
        if (host.isBlank()) return false
        val unsafe = { s: String -> s.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f } }
        if (unsafe(host) || unsafe(path)) return false
        if (path.isNotEmpty() && !path.startsWith("/")) return false
        return true
    }

    private fun putXrayTls(obj: JSONObject, stream: JSONObject) {
        val security = stream.optString("security", "")
        when (security) {
            "tls" -> {
                val tls = stream.optJSONObject("tlsSettings") ?: JSONObject()
                obj.put("tls", JSONObject().apply {
                    put("enabled", true)
                    put("server_name", tls.optString("serverName", ""))
                    val insecure = tls.optBoolean("allowInsecure", false)
                    if (insecure) put("insecure", true)
                    val fp = tls.optString("fingerprint", "")
                    if (fp.isNotEmpty()) {
                        put("utls", JSONObject().apply {
                            put("enabled", true)
                            put("fingerprint", fp)
                        })
                    }
                    val alpn = tls.optJSONArray("alpn")
                    if (alpn != null && alpn.length() > 0) {
                        put("alpn", alpn)
                    }
                })
            }
            "reality" -> {
                val reality = stream.optJSONObject("realitySettings") ?: JSONObject()
                obj.put("tls", JSONObject().apply {
                    put("enabled", true)
                    put("server_name", reality.optString("serverName", ""))
                    put("reality", JSONObject().apply {
                        put("enabled", true)
                        put("public_key", xrayRealityPublicKey(reality))
                        put("short_id", text(reality, "shortId"))
                    })
                    val fp = reality.optString("fingerprint", "chrome")
                    put("utls", JSONObject().apply {
                        put("enabled", true)
                        put("fingerprint", fp)
                    })
                })
            }
        }
    }

    private fun putXrayTransport(obj: JSONObject, stream: JSONObject) {
        when (stream.optString("network", "tcp")) {
            "ws" -> {
                val ws = stream.optJSONObject("wsSettings") ?: return
                obj.put("transport", JSONObject().apply {
                    put("type", "ws")
                    ws.optString("path", "").takeIf { it.isNotEmpty() }?.let { put("path", it) }
                    ws.optJSONObject("headers")?.optString("Host")?.takeIf { it.isNotEmpty() }?.let {
                        put("headers", JSONObject().put("Host", it))
                    }
                })
            }
            "grpc" -> {
                val grpc = stream.optJSONObject("grpcSettings") ?: return
                obj.put("transport", JSONObject().apply {
                    put("type", "grpc")
                    grpc.optString("serviceName", "").takeIf { it.isNotEmpty() }?.let { put("service_name", it) }
                })
            }
            "xhttp", "splithttp" -> {
                val xhttp = stream.optJSONObject("xhttpSettings")
                    ?: stream.optJSONObject("xHTTPSettings")
                    ?: stream.optJSONObject("splithttpSettings") ?: return
                obj.put("transport", JSONObject().apply {
                    put("type", "xhttp")
                    xhttp.optString("path", "").takeIf { it.isNotEmpty() }?.let { put("path", it) }
                    xhttp.optString("host", "").takeIf { it.isNotEmpty() }?.let { put("host", it) }
                    xhttp.optString("mode", "").takeIf { it.isNotEmpty() }?.let { put("mode", it) }
                })
            }
            "httpupgrade" -> {
                val hu = stream.optJSONObject("httpupgradeSettings") ?: return
                obj.put("transport", JSONObject().apply {
                    put("type", "httpupgrade")
                    hu.optString("path", "").takeIf { it.isNotEmpty() }?.let { put("path", it) }
                    hu.optString("host", "").takeIf { it.isNotEmpty() }?.let { put("host", it) }
                })
            }
            "h2" -> {
                val h2 = stream.optJSONObject("httpSettings") ?: return
                obj.put("transport", JSONObject().apply {
                    put("type", "http")
                    h2.optString("path", "").takeIf { it.isNotEmpty() }?.let { put("path", it) }
                    h2.optJSONArray("host")?.let { put("host", it) }
                })
            }
        }
    }

    // ─── HELPERS ────────────────────────────────────────────

    private fun parseQueryParams(uri: Uri): Map<String, String> {
        val params = mutableMapOf<String, String>()
        uri.queryParameterNames?.forEach { key ->
            uri.getQueryParameter(key)?.let { params[key] = it }
        }
        return params
    }

    private fun putTransport(obj: JSONObject, type: String, params: Map<String, String>) {
        when (type) {
            "ws" -> obj.put("transport", JSONObject().apply {
                put("type", "ws")
                params["host"]?.let { put("headers", JSONObject().put("Host", it)) }
                params["path"]?.let { put("path", it) }
            })
            "grpc" -> obj.put("transport", JSONObject().apply {
                put("type", "grpc")
                params["serviceName"]?.let { put("service_name", it) }
            })
            "http", "h2" -> obj.put("transport", JSONObject().apply {
                put("type", "http")
                params["host"]?.let { put("host", listOf(it).toJsonArray()) }
                params["path"]?.let { put("path", it) }
            })
            "httpupgrade" -> obj.put("transport", JSONObject().apply {
                put("type", "httpupgrade")
                params["host"]?.let { put("host", it) }
                params["path"]?.let { put("path", it) }
            })
            "xhttp", "splithttp" -> obj.put("transport", JSONObject().apply {
                put("type", "xhttp")
                params["host"]?.let { put("host", it) }
                params["path"]?.let { put("path", it) }
                params["mode"]?.let { put("mode", it) }
            })
            // "tcp" -> no transport needed
        }
    }

    private fun parseHostPort(s: String): Pair<String, Int>? {
        // Handle [ipv6]:port
        if (s.startsWith("[")) {
            val closeBracket = s.indexOf(']')
            if (closeBracket < 0) return null
            val host = s.substring(1, closeBracket)
            val port = if (closeBracket + 1 < s.length && s[closeBracket + 1] == ':') {
                s.substring(closeBracket + 2).toIntOrNull() ?: 443
            } else 443
            return host to port
        }
        val lastColon = s.lastIndexOf(':')
        if (lastColon < 0) return s to 443
        val host = s.substring(0, lastColon)
        val port = s.substring(lastColon + 1).toIntOrNull() ?: 443
        return host to port
    }

    private fun tryBase64DecodeString(input: String): String? {
        return try {
            String(Base64.decode(input, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
        } catch (_: Exception) {
            try {
                String(Base64.decode(input, Base64.DEFAULT or Base64.NO_WRAP))
            } catch (_: Exception) { null }
        }
    }

    private fun List<String>.toJsonArray(): org.json.JSONArray {
        val arr = org.json.JSONArray()
        forEach { arr.put(it) }
        return arr
    }
}
