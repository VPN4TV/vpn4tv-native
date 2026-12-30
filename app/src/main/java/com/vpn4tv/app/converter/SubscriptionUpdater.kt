package com.vpn4tv.app.converter

import android.content.Context
import android.util.Log
import com.vpn4tv.app.bg.BoxService
import com.vpn4tv.app.constant.Status
import com.vpn4tv.app.database.Profile
import com.vpn4tv.app.database.ProfileManager
import com.vpn4tv.app.database.Settings
import io.nekohasekai.libbox.Libbox
import java.io.File

/**
 * Refresh a profile from its subscription — one implementation for every path
 * that does it: the refresh buttons, the refresh at app launch, the background
 * updater.
 *
 * The background updater used to write the raw subscription body into the
 * profile and run it through Libbox.checkConfig first. Our subscriptions are
 * lists of links, not sing-box JSON, so the check failed on every run ("invalid
 * character 'v'") and no profile was ever refreshed in the background. The
 * buttons regenerated the config correctly but never applied it: new keys only
 * took effect after a reconnect.
 */
object SubscriptionUpdater {

    private const val TAG = "SubscriptionUpdater"
    /** Longer than the connect watchdog waits (StartAgain.limitMs), which ends any start stuck in Starting. */
    private const val START_WAIT_MS = 135_000L

    /** The subscription answered, but with no server in it: Home says so instead of "check the internet". */
    class EmptyKeyException : IllegalStateException("ключ пуст")

    class Outcome(
        /** The sing-box config on disk changed. */
        val configChanged: Boolean,
        /** A bridge sidecar changed. */
        val bridgesChanged: Boolean,
        val userInfo: SubscriptionUserInfo?,
        /** What our server says about "Russia direct" for this profile changed. */
        val routingChanged: Boolean = false,
        /** The subscription lists the servers the tunnel runs in another order: the files were left as they are. */
        val reordered: Boolean = false,
    ) {
        val changed: Boolean get() = configChanged || bridgesChanged || routingChanged
    }

    /** What [store] did with the files of a refreshed subscription. */
    internal class Stored(val configChanged: Boolean, val bridgesChanged: Boolean, val reordered: Boolean)

    /**
     * Generate the files of the subscription [body] and put them at [path].
     *
     * A subscription that lists the same servers in another order is not a change for a tunnel that runs: our
     * server ranks the keys of long subscriptions every few hours, the files follow the order of the keys (the
     * lists of the groups, the port of each bridge), and a reload for it drops every connection (2026-12-12).
     * So while [running] says the profile's tunnel is up or starting, such a refresh leaves the files alone:
     * the tunnel keeps the order it has, and the new one comes with the next refresh that finds the tunnel
     * down or brings a real change. The order alone is told apart by the record next to the config: the mark
     * of the files the last refresh wrote, so that files anything else rewrote since are never taken for it,
     * and the mark of the servers in them ([ConfigGenerator.serversMark]).
     */
    internal fun store(
        body: String,
        path: String,
        portBase: Int = com.vpn4tv.app.xray.XrayBridge.SOCKS_PORT_BASE,
        running: () -> Boolean,
    ): Stored {
        val proxies = ProxyParser.parseSubscription(body)
        if (proxies.isEmpty()) throw EmptyKeyException()
        val result = ConfigGenerator.generateFull(proxies, portBase)
        // Generating changed the proxies above, hence the second parse.
        val servers = ConfigGenerator.serversMark(ProxyParser.parseSubscription(body), portBase)

        fun current(file: String): String? = File(file).takeIf { it.exists() }?.readText()
        val configChanged = current(path) != result.singboxJson
        val bridgesChanged =
            current(ConfigGenerator.xraySidecarPath(path)) != result.xrayJson ||
                current(ConfigGenerator.outlineSidecarPath(path)) != result.outlineJson ||
                current(ConfigGenerator.wgSidecarPath(path)) != result.wgJson ||
                current(ConfigGenerator.olcrtcSidecarPath(path)) != result.olcrtcJson ||
                current(ConfigGenerator.ttSidecarPath(path)) != result.ttJson
        val kept = File(ConfigGenerator.serversRecordPath(path)).takeIf { it.exists() }?.readText()
        if (!configChanged && !bridgesChanged) {
            // Files from before this record existed, or written by something else: the next refresh knows them.
            val now = recordOf(ConfigGenerator.mark(result), servers)
            if (kept != now) com.vpn4tv.app.utils.WholeFiles.write(File(ConfigGenerator.serversRecordPath(path)), now)
            return Stored(configChanged = false, bridgesChanged = false, reordered = false)
        }
        val orderOnly = kept != null && kept == ConfigGenerator.filesMark(path)?.let { recordOf(it, servers) }
        if (orderOnly && running()) {
            return Stored(configChanged = false, bridgesChanged = false, reordered = true)
        }
        ConfigGenerator.writeAll(
            path, result, beside = File(ConfigGenerator.serversRecordPath(path)) to recordOf(ConfigGenerator.mark(result), servers),
        )
        return Stored(configChanged, bridgesChanged, reordered = false)
    }

    private fun recordOf(files: String, servers: String): String = "$files\n$servers\n"

    /** The profile's tunnel is up or on its way up: it runs, or is about to read, the files of the profile. */
    private fun runs(profile: Profile): Boolean {
        if (profile.id != Settings.selectedProfile) return false
        val status = BoxService.globalStatus.value
        return status == Status.Starting || status == Status.Started
    }

    /** Fetch, regenerate the config and its bridge sidecars, update the profile. */
    suspend fun update(
        context: Context, profile: Profile, pastVpnFirst: Boolean = false, mirrorFirst: Boolean = false,
    ): Outcome {
        val sub = HwidService.fetchSubscription(
            context, profile.typed.remoteURL, pastVpnFirst = pastVpnFirst, mirrorFirst = mirrorFirst,
            adding = File(profile.typed.path).length() == 0L,
        )
        val stored = store(sub.body, profile.typed.path) { runs(profile) }
        if (stored.reordered) {
            Log.i(TAG, "${profile.name}: the same servers in another order, the running tunnel keeps its own")
            com.vpn4tv.app.utils.SupportNotes.add("key refresh: the same servers in another order, tunnel kept")
        }

        profile.typed.lastUpdated = java.util.Date()
        if (!sub.title.isNullOrBlank() && sub.title != profile.name) {
            profile.name = sub.title
        }
        sub.updateIntervalHours?.let { hours ->
            profile.typed.autoUpdateInterval = hours.coerceAtLeast(1) * 60
        }
        ProfileManager.update(profile)
        HwidService.saveUserInfo(context, profile.id, sub.userInfo)
        HwidService.saveGeneration(context, profile.id, sub.generation)
        val routingChanged = HwidService.saveRuDirect(context, profile.id, sub.ruDirectOff, sub.ruVpnExtra)
        return Outcome(stored.configChanged, stored.bridgesChanged, sub.userInfo, routingChanged, stored.reordered)
    }

    /**
     * Put a refreshed profile into effect: reload the service when this is the
     * profile it runs and something changed. The reload re-syncs the bridges
     * as well (BoxService.syncBridges), so changed links apply at once.
     * Blocking — call it off the main thread.
     */
    fun applyToRunningService(profile: Profile, outcome: Outcome): Boolean {
        if (!outcome.changed) return false
        if (profile.id != Settings.selectedProfile) return false
        // Connect can be pressed while the refresh at launch runs: that start
        // may have read the old files. Let it finish, then reload it as well.
        val until = android.os.SystemClock.elapsedRealtime() + START_WAIT_MS
        while (BoxService.globalStatus.value == Status.Starting && android.os.SystemClock.elapsedRealtime() < until) {
            Thread.sleep(200)
        }
        if (BoxService.globalStatus.value != Status.Started) return false
        return try {
            val client = Libbox.newStandaloneCommandClient()
            try {
                client.serviceReload()
            } finally {
                client.disconnect()
            }
            Log.i(TAG, "reloaded with the refreshed ${profile.name}")
            true
        } catch (e: Exception) {
            Log.w(TAG, "reload after refresh failed: ${e.message}")
            false
        }
    }
}
