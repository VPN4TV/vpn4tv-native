package com.vpn4tv.app.utils

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.VpnService

/**
 * The other apps on this device that can be a VPN, for the line under «VPN отключён системой». Android tells an app
 * nothing of a VPN that is not its own, so when the system takes the VPN away for another app the screen can only
 * name who that may be (report G6M9L4, 2026-12-10: on a Samsung phone something the customer could not find by the
 * word «VPN» kept taking the VPN back within minutes, and she was sure there was no other VPN).
 *
 * Shown on the device only: the names go neither into «Send to support» nor into the app's notes (Google Play
 * counts a list of installed apps sent off the device as collected data; owner, 2026-12-10: show, do not collect).
 */
object OtherVpnApps {
    /** [allowed]: the user gave the app the VPN permission; null when Android does not say. */
    data class App(val label: String, val pkg: String, val system: Boolean, val allowed: Boolean?)

    /** The app-op behind the VPN consent dialog; AppOpsManager keeps the name itself hidden. */
    private const val OP_ACTIVATE_VPN = "android:activate_vpn"

    /** How many names the line shows before «…». */
    internal const val MAX_NAMES = 5

    /** Every other app with a service answering android.net.VpnService. Binder calls: not for the main thread. */
    fun list(context: Context): List<App> {
        val pm = context.packageManager
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
        @Suppress("DEPRECATION")
        val services = pm.queryIntentServices(Intent(VpnService.SERVICE_INTERFACE), 0)
        return services.mapNotNull { it.serviceInfo?.applicationInfo }
            .filter { it.packageName != context.packageName }
            .distinctBy { it.packageName }
            .map { app ->
                val allowed = try {
                    @Suppress("DEPRECATION")
                    ops?.checkOpNoThrow(OP_ACTIVATE_VPN, app.uid, app.packageName)?.let { it == AppOpsManager.MODE_ALLOWED }
                } catch (t: Throwable) {
                    null
                }
                App(
                    label = runCatching { app.loadLabel(pm).toString() }.getOrDefault(""),
                    pkg = app.packageName,
                    system = app.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                    allowed = allowed,
                )
            }
    }

    /**
     * The names to show, or none. Only the apps the user has allowed to be a VPN when Android names any: no other
     * app can take the VPN without asking. Otherwise every app that could, the user's own before the system's.
     */
    internal fun names(apps: List<App>): List<String> {
        val chosen = apps.filter { it.allowed == true }.ifEmpty { apps }
        val names = chosen.sortedWith(compareBy({ it.system }, { name(it).lowercase() })).map(::name).distinct()
        return if (names.size > MAX_NAMES) names.take(MAX_NAMES) + "…" else names
    }

    private fun name(app: App): String = app.label.replace(Regex("""\s+"""), " ").trim().take(40).ifEmpty { app.pkg }
}
