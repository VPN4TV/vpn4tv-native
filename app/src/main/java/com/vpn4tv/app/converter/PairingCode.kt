package com.vpn4tv.app.converter

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

/**
 * The two ids of the pairing screen: the one in the QR and the ten digits. They stay the same until they have not
 * been on the screen for [KEPT_MS]: the server keeps what the bot sent for an id until it is picked up, so a key that
 * came after the screen had been closed is there when it is opened again. A key that was added ends them.
 */
data class PairingCode(val uuid: String, val digits: String) {
    companion object {
        const val KEPT_MS = 30 * 60_000L

        private fun prefs(context: Context) = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)

        fun current(context: Context): PairingCode = current(prefs(context), System.currentTimeMillis())

        internal fun current(prefs: SharedPreferences, now: Long): PairingCode {
            val uuid = prefs.getString("uuid", null)
            val digits = prefs.getString("digits", null)
            // A time ahead of now was written with a wrong clock: how old the ids are is not known.
            if (uuid != null && digits != null && now - prefs.getLong("at", 0L) in 0 until KEPT_MS) {
                return PairingCode(uuid, digits)
            }
            val fresh = PairingCode(UUID.randomUUID().toString(), (0 until 10).map { (0..9).random() }.joinToString(""))
            prefs.edit().putString("uuid", fresh.uuid).putString("digits", fresh.digits).putLong("at", now).apply()
            return fresh
        }

        /** On the screen at this moment: the half hour starts anew. */
        fun seen(context: Context, shown: PairingCode) = seen(prefs(context), shown, System.currentTimeMillis())

        internal fun seen(prefs: SharedPreferences, shown: PairingCode, now: Long) {
            // Not after they have ended, and not for ids that others have taken the place of.
            if (prefs.getString("uuid", null) == shown.uuid) prefs.edit().putLong("at", now).apply()
        }

        /** A key was added: the server gives the same one again for three minutes, the next screen is for another. */
        fun used(context: Context) = used(prefs(context))

        internal fun used(prefs: SharedPreferences) = prefs.edit().clear().apply()
    }
}
