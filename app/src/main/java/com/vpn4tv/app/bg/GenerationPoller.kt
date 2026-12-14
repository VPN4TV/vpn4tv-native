package com.vpn4tv.app.bg

import android.content.Context
import android.util.Log
import com.vpn4tv.app.converter.HwidService
import com.vpn4tv.app.converter.SubscriptionUpdater
import com.vpn4tv.app.database.ProfileManager
import com.vpn4tv.app.database.Settings
import com.vpn4tv.app.database.TypedProfile
import com.vpn4tv.app.utils.SupportNotes
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * [GenerationWatch] at work in the app: started once with the process, so it runs while
 * the app is open or the VPN service is up, on a thread of its own.
 */
object GenerationPoller {
    private const val TAG = "GenerationPoller"

    private val timer by lazy {
        ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "generation-watch").apply { isDaemon = true }
        }.apply {
            setKeepAliveTime(30, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }
    }

    @Volatile private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        GenerationWatch(
            schedule = { delayMs, action -> timer.schedule(action, delayMs, TimeUnit.MILLISECONDS) },
            random = { untilMs -> if (untilMs <= 0) 0 else (Math.random() * untilMs).toLong() },
            ask = { HwidService.fetchGeneration() },
            known = { known(app) },
            refresh = { id -> refresh(app, id) },
        ).start()
    }

    /** The keys of our own server whose last download carried a generation. */
    private fun known(context: Context): Map<Long, Long> = try {
        runBlocking { ProfileManager.list() }
            .filter { it.typed.type == TypedProfile.Type.Remote && HwidService.ownServer(it.typed.remoteURL) }
            .mapNotNull { profile -> HwidService.loadGeneration(context, profile.id)?.let { profile.id to it } }
            .toMap()
    } catch (e: Exception) {
        emptyMap()
    }

    private fun refresh(context: Context, id: Long): Boolean {
        val profile = runBlocking { ProfileManager.get(id) } ?: return true
        return try {
            SupportNotes.add("key refresh: the key server called for it")
            val outcome = runBlocking { SubscriptionUpdater.update(context, profile, pastVpnFirst = true) }
            Log.i(TAG, "refreshed ${profile.name} on the server's call: config=${outcome.configChanged} bridges=${outcome.bridgesChanged}")
            forgetAGoneServer(context, profile.id, profile.typed.path)
            SubscriptionUpdater.applyToRunningService(profile, outcome)
            if (outcome.configChanged) com.vpn4tv.app.tv.QuickConnectChannel.requestSync(context)
            true
        } catch (e: Exception) {
            Log.w(TAG, "refresh on the server's call failed: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
            SupportNotes.add("key refresh on the server's call failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * The server picked by hand is not in the refreshed key: the choice is dropped, so the
     * tunnel goes back to «auto» instead of asking the core for a server that is gone.
     */
    private fun forgetAGoneServer(context: Context, profileId: Long, configPath: String) {
        if (profileId != Settings.selectedProfile) return
        val saved = com.vpn4tv.app.ui.getSavedServer(context) ?: return
        if (saved == "auto") return
        if (serverTags(File(configPath).readText()).contains(saved)) return
        com.vpn4tv.app.ui.clearSavedServer(context)
        SupportNotes.add("key refresh: the picked server is not in the key any more, back to auto")
    }

    /** The tags of a generated config's outbounds. */
    internal fun serverTags(config: String): Set<String> = try {
        val outbounds = JSONObject(config).optJSONArray("outbounds")
        (0 until (outbounds?.length() ?: 0)).mapNotNull { outbounds?.optJSONObject(it)?.optString("tag")?.takeIf(String::isNotEmpty) }.toSet()
    } catch (e: Exception) {
        emptySet()
    }
}
