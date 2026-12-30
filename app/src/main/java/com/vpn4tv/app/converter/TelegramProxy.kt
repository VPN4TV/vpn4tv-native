package com.vpn4tv.app.converter

import org.json.JSONObject

/**
 * Our proxy for Telegram, for those whose Telegram does not open without one: the key comes through the bot, and the
 * add-key screen was the end of the way for them. The server names it in its answer to a question that brought nothing
 * yet ([PairingPoller]). None of it is in the app: when a proxy gets closed, the next answer names another (owner,
 * 2026-12-30). Where the key is bought in the store, or Telegram opens by itself, the server names none.
 *
 * [link] opens it in the Telegram app of this device. [server] is the address that has just answered; its page with
 * the same link ([page]) is for a TV, which has no Telegram: a phone's camera takes https from a QR code, not tg.
 */
data class TelegramProxy(val link: String, private val server: String) {
    /** The page for the screen with these ten digits: the server shows the link to a code somebody asks for right now. */
    fun page(digits: String): String = "$server/tg?c=$digits"

    companion object {
        /** Nothing but a proxy for Telegram: what a server answers must not open other apps, or other things in this one. */
        private val LINK = Regex("""tg://(?:webproxy|proxy|socks)\?[!-~]+""")

        /** The one in [answer], which came from [url]; null if there is none. */
        internal fun of(answer: JSONObject, url: String): TelegramProxy? {
            val links = answer.optJSONArray("tg") ?: return null
            val link = (0 until links.length()).firstNotNullOfOrNull { i -> (links.opt(i) as? String)?.takeIf(LINK::matches) }
            return link?.let { TelegramProxy(it, url.substringBefore("/poll?")) }
        }
    }
}
