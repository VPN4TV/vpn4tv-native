package com.vpn4tv.app.bg

/**
 * Whether the user's own app list shapes the tunnel.
 *
 * «Only the chosen» with nothing chosen does not: Android would carry this app alone through the VPN and send
 * every other app past it, while the screen says «Connected» (support, 2026-12-26: a phone with the switch on and
 * an empty list, «nothing opens» on any server; owner: «отключать режим только выбранные, если не выбрано ни
 * одного приложения»). The tunnel then takes everything, as with the list off, and the screen of the list turns
 * its switch off on the way out (ui/PerAppProxyScreen).
 */
object PerAppMode {
    /** [chosen]: the apps of the list other than this app itself, which is in the tunnel in any case. */
    fun runs(enabled: Boolean, onlyChosen: Boolean, chosen: Int): Boolean = enabled && !(onlyChosen && chosen == 0)
}
