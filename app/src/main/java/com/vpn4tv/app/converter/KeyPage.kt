package com.vpn4tv.app.converter

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.URLEncoder
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * What a customer of VPN Generator and its clones is given instead of a key: a link to a page with instructions, with the key
 * packed into the link itself. https://…/page.html?search=<data>, g19://open?search=<data>, g19://<data>, vgc://<data>,
 * https://…/vgc://<data>. Taken for a subscription it gave a web page, and no key was added (2026-12-30). Our server reads the
 * same links when they come through the bot (modules/key-page.js there); this is for the ones pasted into the app.
 *
 * <data> is base58 of a gzip or zlib stream of JSON: `subscription` (links; the provider renews what they give), `protocol0` (the
 * main server, or several: VLESS Reality over TCP), `shadowsocks`, `wireguard`. The main server is not in the subscription, and a
 * refresh takes everything anew from the address of the key. So the address stays the page's link, and every download reads it
 * again and puts the two together ([HwidService.fetchSubscription]).
 */
internal class KeyPage private constructor(
    /** The link as it was given, without the words around it: the address of the key. */
    val address: String,
    /** Null: the page holds nothing but [links]. */
    val subscription: String?,
    /** The page's own servers, as links [ProxyParser] reads. */
    val links: List<String>,
    /** «VPN_17_1700000000»: for a key whose subscription has no name of its own. */
    val name: String?,
) {
    companion object {
        private const val DATA = "([1-9A-HJ-NP-Za-km-z]{60,})(?![A-Za-z0-9])"
        private val FORMS = listOf(
            Regex("[?&]search=$DATA"),
            Regex("(?<![A-Za-z0-9+.-])(?!https?:)[A-Za-z][A-Za-z0-9+.-]{1,20}://$DATA"),
        )

        /** A usual key is some 660 characters, 640 bytes of JSON. The link comes from anybody: these end a «zip bomb». */
        private const val MAX_DATA = 8000
        private const val MAX_JSON = 512 * 1024

        /** The key page [text] links to; null for everything else, which is read as before: a usual subscription may have ?search= too. */
        fun read(text: String?): KeyPage? {
            if (text.isNullOrEmpty() || !text.contains("://")) return null
            for (form in FORMS) {
                val match = form.find(text) ?: continue
                val json = decode(match.groupValues[1]) ?: continue
                return of(addressAround(text, match.range), json)
            }
            return null
        }

        /**
         * A line of a pasted text as what is to be added: a key page with a subscription as its address, one without as its servers,
         * anything else as it is.
         */
        fun unfold(line: String): List<String> {
            val page = read(line) ?: return listOf(line)
            return if (page.subscription != null) listOf(page.address) else page.links
        }

        /** [match] with everything up to the nearest space or quote on both sides. */
        private fun addressAround(text: String, match: IntRange): String {
            val ends = { c: Char -> c.isWhitespace() || c in "\"'<>" }
            var from = match.first
            var to = match.last + 1
            while (from > 0 && !ends(text[from - 1])) from--
            while (to < text.length && !ends(text[to])) to++
            return text.substring(from, to)
        }

        private fun decode(data: String): JSONObject? {
            if (data.length > MAX_DATA) return null
            return try {
                val packed = base58(data)
                val gzip = packed.size > 2 && packed[0] == 0x1f.toByte() && packed[1] == 0x8b.toByte()
                val stream = ByteArrayInputStream(packed).let { if (gzip) GZIPInputStream(it) else InflaterInputStream(it) }
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > MAX_JSON) return null
                }
                JSONObject(out.toString("UTF-8")).takeIf { json -> CONTENTS.any { !json.isNull(it) } }
            } catch (_: Exception) {
                null
            }
        }

        private val CONTENTS = listOf("subscription", "protocol0", "shadowsocks", "wireguard")
        private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

        /** Ten digits at a time, as many as fit a Long: one by one it is ten times the work on a number of thousands of bits. */
        private fun base58(text: String): ByteArray {
            var number = BigInteger.ZERO
            for (part in text.chunked(10)) {
                var digits = 0L
                var weight = 1L
                for (c in part) {
                    digits = digits * 58 + ALPHABET.indexOf(c)
                    weight *= 58
                }
                number = number.multiply(BigInteger.valueOf(weight)).add(BigInteger.valueOf(digits))
            }
            val bytes = number.toByteArray()
            // The sign's own byte. Packed data never begins with a zero.
            return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
        }

        private fun of(address: String, json: JSONObject): KeyPage {
            val name = json.optJSONObject("config")?.text("name")?.take(60)
            val label = name ?: "VPN Generator"
            return KeyPage(address, subscription(json.opt("subscription")), realities(json, label) + shadowsocks(json, label) + awg(json, label), name)
        }

        private fun subscription(value: Any?): String? =
            many(value).filterIsInstance<String>().firstOrNull { SUBSCRIPTION.matches(it) }

        private val SUBSCRIPTION = Regex("https://[^\\s\"'<>]+")

        /** As the page itself does it: without the spare ones (fallback), by their priority. */
        private fun realities(json: JSONObject, label: String): List<String> = many(json.opt("protocol0"))
            .filterIsInstance<JSONObject>()
            .filter { !it.optBoolean("fallback") }
            .sortedBy { it.optInt("priority") }
            .mapNotNull { server -> endpoint(server.text("address"), server.text("port"))?.let { it to server } }
            .filter { (_, server) -> server.text("id") != null }
            .mapIndexed { index, (endpoint, server) ->
                val params = listOf(
                    "security" to "reality", "encryption" to "none", "headerType" to "none", "fp" to "chrome", "type" to "tcp",
                    "flow" to "xtls-rprx-vision", "pbk" to server.text("publicKey"), "sni" to server.text("serverName"),
                    "sid" to server.text("shortId"),
                )
                "vless://${encoded(server.text("id")!!)}@$endpoint?${query(params)}#${encoded(label + if (index > 0) " ${index + 1}" else "")}"
            }

        @OptIn(ExperimentalEncodingApi::class)
        private fun shadowsocks(json: JSONObject, label: String): List<String> {
            val server = json.optJSONObject("shadowsocks") ?: return emptyList()
            val endpoint = endpoint(server.text("host"), server.text("port")) ?: return emptyList()
            val secret = "${server.text("cipher") ?: return emptyList()}:${server.text("password") ?: return emptyList()}"
            // The first bytes of the connection, Outline's way: not trimmed, it may be spaces and control characters.
            val prefix = server.optJSONObject("outline")?.optString("prefix").orEmpty()
            val params = if (prefix.isEmpty()) "" else "?prefix=${encoded(prefix)}"
            return listOf("ss://${Base64.encode(secret.toByteArray())}@$endpoint$params#${encoded("$label SS")}")
        }

        /** WireGuard with AmneziaWG's disguise only: a plain one does not get through in Russia and would only litter the list. */
        private fun awg(json: JSONObject, label: String): List<String> {
            val wireguard = json.optJSONObject("wireguard") ?: return emptyList()
            val own = wireguard.optJSONObject("Interface") ?: return emptyList()
            val peer = wireguard.optJSONObject("Peer") ?: return emptyList()
            val set = { key: String -> own.text(key) ?: peer.text(key) }
            val pair = { one: String, two: String -> set(one)?.let { a -> set(two)?.let { b -> "$a-$b" } } }
            // The words of our wg:// links (ProxyParser.parseWgUri): the sizes go in pairs.
            val disguise = listOf(
                "awg_jc" to set("Jc"), "fake_packets" to pair("Jmin", "Jmax"), "fake_packets_size" to pair("S1", "S2"),
                "awg_h1" to set("H1"), "awg_h2" to set("H2"), "awg_h3" to set("H3"), "awg_h4" to set("H4"),
            )
            val privateKey = own.text("PrivateKey")
            val publicKey = peer.text("PublicKey")
            val at = peer.text("Endpoint")?.split(":")?.takeIf { it.size == 2 }
            if (disguise.all { it.second == null } || privateKey == null || publicKey == null || at == null) return emptyList()
            val endpoint = endpoint(at[0], at[1]) ?: return emptyList()
            val params = listOf(
                "local_address" to own.text("Address").orEmpty().split(",").joinToString(",") { it.trim() },
                "private_key" to privateKey, "peer_public_key" to publicKey, "server" to at[0], "server_port" to at[1],
                "pre_shared_key" to peer.text("PresharedKey"),
            ) + disguise
            return listOf("wg://$endpoint?${query(params)}#${encoded("$label AWG")}")
        }

        private fun many(value: Any?): List<Any> = when (value) {
            null, JSONObject.NULL -> emptyList()
            is JSONArray -> (0 until value.length()).mapNotNull { value.opt(it) }
            else -> listOf(value)
        }

        private fun JSONObject.text(key: String): String? =
            if (isNull(key)) null else optString(key).trim().takeIf { it.isNotEmpty() }

        /** «host:port» that can stand in a link; null for anything a link would read as something else. */
        private fun endpoint(host: String?, port: String?): String? {
            if (host == null || !HOST.matches(host) || port?.toIntOrNull() !in 1..65535) return null
            return if (host.contains(':') && !host.startsWith("[")) "[$host]:$port" else "$host:$port"
        }

        private val HOST = Regex("[^\\s/@?#%\\\\]+")

        private fun query(params: List<Pair<String, String?>>): String =
            params.mapNotNull { (key, value) -> value?.let { "$key=${encoded(it)}" } }.joinToString("&")

        private fun encoded(text: String): String = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
    }
}
