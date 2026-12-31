package com.vpn4tv.app.converter

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import org.json.JSONException
import org.json.JSONObject

/**
 * Links that carry a whole AmneziaWG config.
 *
 *     awg://<base64url of the .conf>[#<name>]    our subscription, one line per server; amneziawg:// is the same
 *                                                link under the name Incy gives it
 *     vpn://<base64url>[#<name>]                 AmneziaVPN: 4 bytes of length + zlib JSON; 3x-ui: the .conf itself
 *
 * The .conf goes to the bridge as it is, with every key of AmneziaWG 1.0 to 3.1: the version is in its keys, and
 * this code never asks for it. The desktop has the same code (amneziaLinks.ts), Apple too.
 */
object AmneziaLinks {
    private val BASE64_BODY = Regex("[A-Za-z0-9+/_-]+={0,2}")
    private const val MAX_JSON_BYTES = 16 * 1024 * 1024

    /** What a vpn:// link holds: a .conf for the bridge, or the Xray JSON of an xray container. */
    sealed interface VpnContent {
        class Config(val ini: String) : VpnContent
        class Xray(val json: JSONObject, val name: String) : VpnContent
    }

    private class Link(val bytes: ByteArray, val name: String)

    fun isAwgLink(line: String): Boolean =
        line.startsWith("awg://", ignoreCase = true) || line.startsWith("amneziawg://", ignoreCase = true)

    fun isVpnLink(line: String): Boolean = line.startsWith("vpn://", ignoreCase = true)

    /**
     * Detects a wg-quick / AmneziaWG INI. We require `[Interface]` and a PrivateKey line so random files with a
     * bracketed section header don't get misrouted here, and a [Peer] section or a PublicKey line, which the bridge
     * needs to accept the config.
     */
    fun looksLikeWgIni(text: String): Boolean =
        text.contains("[Interface]", ignoreCase = true) &&
            text.contains("PrivateKey", ignoreCase = true) &&
            (text.contains("[Peer]", ignoreCase = true) || text.contains("PublicKey", ignoreCase = true))

    /** The .conf of an awg:// link with the name of the server as its first line; null when it is not one. */
    fun awgConfig(uri: String): String? = split(uri)?.let(::plainConfig)

    /** [dns1], [dns2]: for the places AmneziaVPN leaves for its own servers, when the link names none. */
    fun vpnContent(uri: String, dns1: String, dns2: String): VpnContent? {
        val link = split(uri) ?: return null
        val root = amneziaJson(link.bytes) ?: return plainConfig(link)?.let { VpnContent.Config(it) }
        val name = oneLine(text(root, "description")).ifEmpty { oneLine(text(root, "hostName")) }.ifEmpty { "AmneziaVPN" }
        val array = root.optJSONArray("containers") ?: return null
        val all = (0 until array.length()).mapNotNull { array.optJSONObject(it) }
        val byDefault = text(root, "defaultContainer")
        val containers = all.sortedBy { if (text(it, "container") == byDefault) 0 else 1 }
        for (container in containers) {
            val protocol = container.optJSONObject("awg") ?: container.optJSONObject("wg") ?: container.optJSONObject("wireguard")
            val lastConfig = json(text(protocol, "last_config")) ?: continue
            val config = text(lastConfig, "config")
            if (config.isBlank()) continue
            val filled = config
                .replace("\$PRIMARY_DNS", text(root, "dns1").ifEmpty { dns1 })
                .replace("\$SECONDARY_DNS", text(root, "dns2").ifEmpty { dns2 })
            return VpnContent.Config(named(withMtu(filled, text(lastConfig, "mtu")), name))
        }
        // An amnezia-xray container carries a full Xray JSON config.
        for (container in containers) {
            return VpnContent.Xray(json(text(container.optJSONObject("xray"), "last_config")) ?: continue, name)
        }
        return null
    }

    /** A name in one line: a line break in it would bring a line of its own into the config, another Endpoint. */
    private fun oneLine(name: String): String =
        name.map { if (it < ' ' || it in '\u007f'..'\u009f' || it == '\u2028' || it == '\u2029') ' ' else it }
            .joinToString("").trim()

    private fun named(config: String, name: String): String = if (name.isEmpty()) config else "# $name\n$config"

    @OptIn(ExperimentalEncodingApi::class)
    private fun split(uri: String): Link? {
        val rest = uri.trim().substringAfter("://")
        val hash = rest.indexOf('#')
        val body = (if (hash < 0) rest else rest.substring(0, hash)).trim()
        if (!BASE64_BODY.matches(body)) return null
        val bytes = try {
            Base64.withPadding(Base64.PaddingOption.ABSENT)
                .decode(body.trimEnd('=').replace('-', '+').replace('_', '/'))
        } catch (_: IllegalArgumentException) {
            return null
        }
        return Link(bytes, if (hash < 0) "" else oneLine(percentDecoded(rest.substring(hash + 1))))
    }

    /** %XX as UTF-8, "+" a plus; the text as written when it does not decode. URLDecoder puts U+FFFD there instead. */
    private fun percentDecoded(text: String): String {
        if ('%' !in text) return text
        val source = text.toByteArray(Charsets.UTF_8)
        val bytes = ByteArray(source.size)
        var length = 0
        var at = 0
        while (at < source.size) {
            if (source[at] == '%'.code.toByte()) {
                val high = source.getOrNull(at + 1)?.let { Character.digit(it.toInt(), 16) } ?: -1
                val low = source.getOrNull(at + 2)?.let { Character.digit(it.toInt(), 16) } ?: -1
                if (high < 0 || low < 0) return text
                bytes[length++] = (high * 16 + low).toByte()
                at += 3
            } else {
                bytes[length++] = source[at++]
            }
        }
        return utf8(bytes.copyOf(length)) ?: text
    }

    /** Null when the bytes are not UTF-8. */
    private fun utf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    /** Without a byte order mark: our line with the name goes in front of the text. */
    private fun plainConfig(link: Link): String? =
        utf8(link.bytes)?.removePrefix("\uFEFF")?.takeIf(::looksLikeWgIni)?.let { named(it, link.name) }

    /**
     * AmneziaVPN's JSON: after 4 bytes of its length, or without compression. The length is a hint only (000000ff in
     * some keys) and a check: a multi-gigabyte one is a page of HTML or another random body.
     */
    private fun amneziaJson(bytes: ByteArray): JSONObject? {
        if (bytes.size >= 5 && ByteBuffer.wrap(bytes).int in 1..MAX_JSON_BYTES) {
            inflated(bytes, 4)?.let { return json(String(it, Charsets.UTF_8)) }
        }
        return utf8(bytes)?.takeIf { it.trimStart().startsWith("{") }?.let(::json)
    }

    private fun inflated(bytes: ByteArray, offset: Int): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(bytes, offset, bytes.size - offset)
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) return null
                out.write(buffer, 0, count)
                if (out.size() > MAX_JSON_BYTES) return null
            }
            out.toByteArray()
        } catch (_: DataFormatException) {
            null
        } finally {
            inflater.end()
        }
    }

    /** AmneziaVPN keeps the MTU beside the config. Without it the bridge takes 1420, and full packets break up. */
    private fun withMtu(config: String, mtu: String): String {
        if (!Regex("\\d{3,5}").matches(mtu)) return config
        val lines = config.split("\n")
        if (lines.any { Regex("\\s*MTU\\s*=.*", RegexOption.IGNORE_CASE).matches(it) }) return config
        val head = lines.indexOfFirst { it.trim().equals("[Interface]", ignoreCase = true) }
        if (head < 0) return config
        val end = if (lines[head].endsWith("\r")) "\r" else ""
        return (lines.take(head + 1) + "MTU = $mtu$end" + lines.drop(head + 1)).joinToString("\n")
    }

    private fun text(source: JSONObject?, key: String): String =
        if (source == null || source.isNull(key)) "" else source.optString(key)

    private fun json(text: String): JSONObject? = try {
        if (text.isBlank()) null else JSONObject(text)
    } catch (_: JSONException) {
        null
    }
}
