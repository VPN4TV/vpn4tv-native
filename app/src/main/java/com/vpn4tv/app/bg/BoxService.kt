package com.vpn4tv.app.bg

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import go.Seq
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SystemProxyStatus
import com.vpn4tv.app.Application
import com.vpn4tv.app.R
import com.vpn4tv.app.ui.MainActivity
import com.vpn4tv.app.constant.Action
import com.vpn4tv.app.constant.Alert
import com.vpn4tv.app.constant.ServiceMode
import com.vpn4tv.app.constant.Status
import com.vpn4tv.app.database.Profile
import com.vpn4tv.app.database.ProfileManager
import com.vpn4tv.app.database.Settings
import com.vpn4tv.app.ktx.hasPermission
import com.vpn4tv.app.utils.SupportNotes
import com.vpn4tv.app.outline.OutlineDynamicKeys.State as OutlineKeyState
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

class BoxService(private val service: Service, private val platformInterface: PlatformInterface) : CommandServerHandler {
    /**
     * This VPN is Android's always-on VPN (Android 10+ can tell; read by
     * VPNService at every start command): the system, not the user, turns
     * it on and off. [lockdown]: connections without the VPN are blocked.
     */
    data class AlwaysOnVpn(val lockdown: Boolean)

    /**
     * How a start ended, as it happens: the phone's haptic feedback, the one
     * question the app may ask after a connect (ConnectFeedback), and the days
     * of use counted for it (UsageMilestones).
     */
    enum class StartOutcome { Connected, Failed }

    companion object {
        private const val PROFILE_UPDATE_INTERVAL = 15L * 60 * 1000 // 15 minutes in milliseconds
        private const val TAG = "BoxService"

        // Reload requests this close together cost one reload.
        private const val RELOAD_COALESCE_MS = 1500L

        // A reload or a stop that takes longer never ends ([HangWatch]). Of 202 reloads in the customers' reports
        // the longest took 38 s, nine in ten under 7 s.
        private const val RELOAD_LIMIT_MS = 90_000L
        private const val STOP_LIMIT_MS = 30_000L

        // What the reports of a hang get before the process ends.
        private const val HANG_REPORT_MS = 12_000L

        // How long a start waits for the one-time upgrade of the saved configs.
        private const val CONFIG_UPGRADE_WAIT_MS = 10_000L

        // Runs ConnectedProbes' requests; its thread ends when it has been idle for a while.
        private val probeTimer by lazy {
            java.util.concurrent.ScheduledThreadPoolExecutor(1) { task ->
                Thread(task, "connected-probes").apply { isDaemon = true }
            }.apply {
                setKeepAliveTime(30, java.util.concurrent.TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }
        }

        // Outline keys that did not come before a start are fetched again after
        // it: once when "auto" has tested its servers, once more a little later.
        private val OUTLINE_AGAIN_PAUSES_MS = listOf(5_000L, 15_000L)
        val globalStatus = MutableLiveData(Status.Stopped)

        // What the service that runs now is: ProxyService or VPNService.
        @Volatile private var runsAsProxy = false

        /**
         * Proxy mode as it is now: that of the service that runs, else the setting's. The setting may be changed
         * while a service runs and counts from the next start on: read at a reload, it gave a ProxyService a config
         * with a tun, which that service cannot make («configure tun interface: invalid argument», reports 7J2JJB
         * and TWPSDK), and would take a VPNService's tunnel away without a word.
         */
        val proxyMode: Boolean
            get() = if (globalStatus.value == Status.Stopped) Settings.isProxyMode else runsAsProxy

        /** Why the last start failed or the VPN stopped by itself: the line under the status on Home. */
        val lastError = MutableLiveData<ServiceError?>(null)

        /** Null when the VPN is not always-on, not running, or Android cannot tell. */
        val alwaysOn = MutableLiveData<AlwaysOnVpn?>(null)

        private val outcomes = MutableSharedFlow<StartOutcome>(extraBufferCapacity = 4)

        /** Not replayed: an outcome nobody collects (the app in the background) is dropped. */
        val startOutcomes: SharedFlow<StartOutcome> = outcomes.asSharedFlow()

        /**
         * Counted first (the days of use the app's offers and the rating
         * request wait for, from any start: the app, the tile, the widget),
         * then told to whoever listens: the counts are current by then.
         */
        private fun report(outcome: StartOutcome) {
            try {
                UsageMilestones.record(outcome)
            } catch (e: Exception) {
                Log.w(TAG, "usage not counted: ${e.message}")
            }
            outcomes.tryEmit(outcome)
        }

        // Connect attempts, for the watchdog. Static: a watchdog armed by an earlier
        // BoxService instance must see the newer attempts too.
        private val connectAttempt = java.util.concurrent.atomic.AtomicInteger()
        private val recentAttempts = java.util.ArrayDeque<Long>()
        @Volatile private var startStage = ""

        // Set by the post-connect FakeDNS health check when the proxy is
        // provably alive but the fakeip/domain path is broken on this
        // network/router. While set, the config pipeline strips FakeDNS, so the
        // auto-disable reload converges (no probe→reload loop). CLEARED at the
        // start of every fresh user-initiated connect (startService), so a flag
        // set on a previously-broken network or by a transient blip is re-tested
        // rather than permanently forfeiting the DNS-bypass. The auto-disable
        // reload uses serviceReload (not startService), so it doesn't clear the
        // flag it just set.
        @Volatile
        var fakeDnsAutoDisabled = false

        /** The servers the core refused in this session (OutboundSkip) and the user was told about: once each. */
        @Volatile
        var toldLeftOut: Set<String> = emptySet()

        /** The DNS servers the core was last started with, in words (injectProbedDns); null before a start. */
        @Volatile
        var dnsInUse: String? = null

        /** The config the core was last given in this process (a start, a reload, a retry), for the report. */
        @Volatile
        var lastConfig: String? = null


        /** False when Android refused the start (the tile and the widget open the app then). */
        fun start(): Boolean {
            val intent =
                runBlocking {
                    withContext(Dispatchers.IO) {
                        Intent(Application.application, Settings.serviceClass())
                    }
                }
            // From the background (the per-app screen restarts the service after the
            // stop has ended, the user may have left the app) Android 12+ refuses
            // a foreground start in proxy mode: VPN consent exempts only VPNService.
            return try {
                ContextCompat.startForegroundService(Application.application, intent)
                true
            } catch (e: IllegalStateException) {
                Log.e(TAG, "start refused: ${e.message}")
                lastError.postValue(ServiceError.of(Alert.StartService, e.message))
                false
            }
        }

        /**
         * The restart after a kill was switched on or off: with the VPN running, the service that brings it back
         * (RestartService) starts or stops with the setting. The app is on screen then.
         */
        fun refreshRestartAfterKill() {
            val now = globalStatus.value
            if (now == Status.Started || now == Status.Starting) RestartService.sync(Application.application)
        }

        fun stop() {
            Application.application.sendBroadcast(
                Intent(Action.SERVICE_CLOSE).setPackage(
                    Application.application.packageName,
                ),
            )
        }

        /**
         * Makes [profile] the key the VPN uses. A tunnel that is up goes over
         * to it at once, as on the desktop and on Apple. It used to stay with
         * the previous key until the next connect, while Home already named
         * the new one. A key that has never been read from its server has
         * nothing to go over to: the tunnel stays, and the refresh that brings
         * its servers reloads it. Off the main thread.
         */
        fun chooseKey(profile: Profile) {
            if (Settings.selectedProfile == profile.id) return
            Settings.selectedProfile = profile.id
            if (File(profile.typed.path).length() > 0) reloadIfRunning()
        }

        /**
         * Reload the running service after a setting the config is built
         * from changed. The same path as every other reload: the command
         * server's serviceReload, which waits for a start or reload in
         * progress and merges a burst of requests into one (ReloadGate). A
         * start still running gets it too: it may have read the setting
         * before the change.
         */
        @OptIn(DelicateCoroutinesApi::class)
        fun reloadIfRunning() {
            val now = globalStatus.value
            if (now != Status.Started && now != Status.Starting) return
            GlobalScope.launch(Dispatchers.IO) {
                try {
                    val client = Libbox.newStandaloneCommandClient()
                    try { client.serviceReload() } finally { client.disconnect() }
                } catch (e: Exception) {
                    Log.w(TAG, "reload after a settings change failed: ${e.message}")
                }
            }
        }
    }

    var fileDescriptor: ParcelFileDescriptor? = null

    private val status get() = globalStatus
    private val binder = ServiceBinder(status)
    private val notification = ServiceNotification(status, service)
    private lateinit var commandServer: CommandServer

    // Starts and reloads run one at a time, and a burst of reload requests is
    // one reload (ReloadGate). A stop waits here too, for a limited time: the
    // core finishes a reload that is already inside it even when the service is
    // closed under it, and only the stop can close what that reload started.
    private val reloadGate = ReloadGate(RELOAD_COALESCE_MS)

    // Set while this service's command server is being closed. A reload that
    // was already inside serviceReload0 when the service stopped must not reach
    // the closed server: the core still starts an instance there, nothing ever
    // closes it, and it holds a tun and cache.db next to the next session's.
    @Volatile
    private var closing = false

    private var receiverRegistered = false
    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Action.SERVICE_CLOSE -> {
                        stopService()
                    }

                    Intent.ACTION_TIME_CHANGED -> clockSet()

                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            serviceUpdateIdleMode()
                        }
                    }
                }
            }
        }

    private fun startCommandServer() {
        Log.d(TAG, "startCommandServer()")
        val commandServer = CommandServer(this, platformInterface)
        commandServer.start()
        this.commandServer = commandServer
        closing = false
        startJournalLog()
        // The lines about the device's networks, at every change: into the core's log as well.
        NetworkWatch.journal = networkJournal
        Log.d(TAG, "commandServer started")
    }

    private val networkJournal: (String, Boolean) -> Unit = { line, trouble -> writeToCoreLog(line, trouble) }

    /**
     * The core's lines as the Logs screen gets them, for SessionJournal: its
     * warnings and errors go to the storage with the notes, so a report from
     * the app's next run still has them.
     */
    private var journalLog: com.vpn4tv.app.utils.CommandClient? = null

    private fun startJournalLog() {
        stopJournalLog()
        journalLog = com.vpn4tv.app.utils.CommandClient(
            GlobalScope,
            com.vpn4tv.app.utils.CommandClient.ConnectionType.Log,
            object : com.vpn4tv.app.utils.CommandClient.Handler {
                override fun appendLogs(messages: List<String>) = com.vpn4tv.app.utils.SessionJournal.coreLines(messages)
            },
        ).also { it.connect() }
    }

    private fun stopJournalLog() {
        journalLog?.disconnect()
        journalLog = null
    }

    private var lastProfileName = ""

    private suspend fun startService() = reloadGate.start { startService0() }

    private suspend fun startService0() {
        Log.d(TAG, "startService() begin")
        SupportNotes.newSession()
        // Before the tun comes up: what the device's networks are without the VPN goes down first.
        NetworkWatch.start()
        try {
            withContext(Dispatchers.Main) {
                notification.show(lastProfileName, R.string.status_connecting)
            }

            // The saved configs are upgraded once after an update, off the
            // main thread (SavedConfigUpgrade): a start at boot right after an
            // update must read the upgraded file. Normally long done; a stuck
            // upgrade only costs this wait, then the file on disk is used as is
            // and the service is reloaded once the upgrade has rewritten it.
            markStage("config-upgrade")
            if (!SavedConfigUpgrade.awaitDone(CONFIG_UPGRADE_WAIT_MS)) {
                Log.w(TAG, "saved config upgrade not done after ${CONFIG_UPGRADE_WAIT_MS}ms, starting with the file as it is")
                SavedConfigUpgrade.startedWithoutIt()
            }

            val selectedProfileId = Settings.selectedProfile
            Log.d(TAG, "selectedProfile=$selectedProfileId")
            if (selectedProfileId == -1L) {
                Log.w(TAG, "No profile selected")
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            val profile = ProfileManager.get(selectedProfileId)
            if (profile == null) {
                Log.w(TAG, "Profile $selectedProfileId not found")
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            Log.d(TAG, "Profile: ${profile.name}, path=${profile.typed.path}")
            val configFile = File(profile.typed.path)

            // Auto-recovery for the "profile row exists but config JSON is
            // missing/empty" state. Real user report from 50016: migration
            // from the Flutter fork created the Profile row but the initial
            // subscription download failed (network hiccup / DNS / rate
            // limit), leaving an empty file and a permanent "EmptyConfiguration:
            // unknown" error because nothing retried on subsequent boots. If
            // this is a remote profile, pull the subscription inline before
            // failing so the user doesn't need to guess how to recover.
            val configMissing = !configFile.exists() || configFile.length() == 0L
            if (configMissing) {
                val remoteUrl = profile.typed.remoteURL
                if (remoteUrl.isEmpty()) {
                    Log.w(TAG, "Config file not found for local profile: ${profile.typed.path}")
                    stopAndAlert(Alert.EmptyConfiguration)
                    return
                }
                Log.i(TAG, "Config empty, fetching subscription inline: ${com.vpn4tv.app.utils.LogPrivacy.link(remoteUrl)}")
                try {
                    val sub = com.vpn4tv.app.converter.HwidService.fetchSubscription(
                        service.applicationContext, remoteUrl, adding = true,
                    )
                    val proxies = com.vpn4tv.app.converter.ProxyParser.parseSubscription(sub.body)
                    if (proxies.isEmpty()) {
                        stopAndAlert(Alert.EmptyConfiguration, "subscription returned no proxies")
                        return
                    }
                    val result = com.vpn4tv.app.converter.ConfigGenerator.generateFull(proxies)
                    com.vpn4tv.app.converter.ConfigGenerator.writeAll(profile.typed.path, result)
                    if (!sub.title.isNullOrBlank() && sub.title != profile.name) {
                        profile.name = sub.title
                    }
                    profile.typed.lastUpdated = java.util.Date()
                    ProfileManager.update(profile)
                    Log.i(TAG, "Inline recovery OK: ${proxies.size} proxies written to ${profile.typed.path}")
                } catch (e: Exception) {
                    Log.e(TAG, "Inline subscription fetch failed: ${e.javaClass.simpleName}: ${com.vpn4tv.app.utils.LogPrivacy.redactLinks(e.message)}")
                    stopAndAlert(Alert.CreateService, "subscription fetch failed: ${e.message}", ServiceError.Reason.KeyDownloadFailed)
                    return
                }
            }

            var content = configFile.readText()
            if (content.isBlank()) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            // Re-test FakeDNS on every fresh (user-initiated) connect: clear the
            // process-sticky auto-disable so a flag set on a previously-broken
            // network (or by a transient blip) doesn't permanently forfeit the
            // DNS-bypass. The post-connect health check re-evaluates and only
            // re-disables if the fakeip path is still genuinely broken here.
            // (The auto-disable reload goes through serviceReload, not
            // startService, so it does not clear the flag it just set.)
            fakeDnsAutoDisabled = false
            // The mark in a report's first line is about this session; until 5.8.5 it was written once and stayed
            // «true» for good, long after the check that set it (reports 29LH9W and KV2W9S, 2026-12-26).
            Application.application.getSharedPreferences("session", android.content.Context.MODE_PRIVATE)
                .edit().putBoolean("fakeDns_auto_disabled", false).apply()
            OutsideVpnGuard.ownerLookupBroken = false
            RussiaDirectRuntime.newSession()

            markStage("transforms")
            // The config without "Russia direct": what a start that fails with
            // it is retried with, and what 5.3.3 ran.
            val base = try {
                applyConfigTransforms(content)
            } catch (e: Exception) {
                Log.e(TAG, "config transform (proxy-mode) failed: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
                stopAndAlert(Alert.CreateService, "proxy-mode rewrite: ${e.message}")
                return
            }
            content = base

            lastProfileName = profile.name
            withContext(Dispatchers.Main) {
                notification.show(lastProfileName, R.string.status_connecting)
            }

            DefaultNetworkMonitor.start()

            // Record which bridges this session needs. consumeCrashLog reads
            // these on the next launch and logs xray/outline/wireproxy next to
            // any Go crash dump — lets us correlate residual races with the
            // bridge subset that was running (and feeds the planned server
            // upload).
            val xraySidecar = File(com.vpn4tv.app.converter.ConfigGenerator.xraySidecarPath(profile.typed.path))
            val outlineSidecar = File(com.vpn4tv.app.converter.ConfigGenerator.outlineSidecarPath(profile.typed.path))
            val wgSidecar = File(com.vpn4tv.app.converter.ConfigGenerator.wgSidecarPath(profile.typed.path))
            val olcrtcSidecar = File(com.vpn4tv.app.converter.ConfigGenerator.olcrtcSidecarPath(profile.typed.path))
            val ttSidecar = File(com.vpn4tv.app.converter.ConfigGenerator.ttSidecarPath(profile.typed.path))
            Application.application
                .getSharedPreferences("session", android.content.Context.MODE_PRIVATE)
                .edit()
                .putBoolean("xray", xraySidecar.exists())
                .putBoolean("outline", outlineSidecar.exists())
                .putBoolean("wireproxy", wgSidecar.exists())
                .putBoolean("olcrtc", olcrtcSidecar.exists())
                .putBoolean("trusttunnel", ttSidecar.exists())
                .putLong("started_at", System.currentTimeMillis())
                .apply()

            // After a reboot the system lets this app protect sockets only once
            // VpnService.prepare has made it the VPN app again. openTun calls it,
            // but the bridges start before that, and at boot (BootReceiver) no
            // activity has called it either: their first sockets would go out
            // unprotected and end up in the tunnel once it is up.
            (service as? android.net.VpnService)?.let { vpn ->
                try {
                    if (android.net.VpnService.prepare(vpn) != null) {
                        Log.w(TAG, "no VPN permission: the bridges start unprotected, the core will refuse")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "VpnService.prepare before the bridges failed: ${e.message}")
                }
            }

            // A fresh start brings every bridge up from scratch, as before: the
            // record of what runs is cleared, so syncBridges starts them all.
            synchronized(bridgeLock) {
                runningBridgeSidecars.clear()
                outlineOutcomes = emptyList()
                bridgeSession++
            }
            // A new session: a server the core refuses is told about again.
            toldLeftOut = emptySet()
            markStage("bridges")
            syncBridges(profile.typed.path)?.let { error ->
                stopAndAlert(Alert.CreateService, error)
                return
            }
            // A server whose Outline key did not come has no bridge: "Connected"
            // with it chosen, or with nothing else to go through, would be a lie.
            outlineStartVerdict(base)?.let { (reason, detail) ->
                stopAndAlert(Alert.CreateService, detail, reason)
                return
            }

            markStage("russia-direct")
            var routed = RussiaDirectRuntime.prepare(Application.application, base, selectedProfileId)
            content = routed.content
            // Whether the running config actually carries FakeDNS — used to arm
            // the post-connect health check only when it's worth checking.
            fakeDnsInConfig = content.contains("\"dns-fakeip\"")

            markStage("core")
            Log.d(TAG, "Starting sing-box with config ${content.length} bytes...")
            // The whole config, servers and keys included: debug builds only
            // (release builds strip Log.d as well, see proguard-rules.pro).
            if (com.vpn4tv.app.BuildConfig.DEBUG) {
                BridgeAuth.redact(content).chunked(3000).forEachIndexed { idx, chunk ->
                    Log.d(TAG, "singbox config[$idx]: $chunk")
                }
            }
            try {
                Log.d(TAG, "Calling commandServer.startOrReloadService()")
                startCore(content)
                Log.d(TAG, "startOrReloadService completed successfully")
            } catch (e: Exception) {
                Log.e(TAG, "startOrReloadService FAILED: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
                lastError.postValue(ServiceError.of(Alert.CreateService, e.message))
                if (restartForInternalStorage(e.message)) return
                // A start that fails with "Russia direct" is retried without
                // it; if that fails too, the block was not the cause and the
                // error is the one the user saw before.
                // Without it means with the torrents rule alone: torrents go direct in every mode.
                val fallback = RussiaDirectRuntime.torrentsOnly(base, "session")
                if (content == base || content == fallback || closing) {
                    stopAndAlert(Alert.CreateService, e.message)
                    return
                }
                Log.w(TAG, "start with Russia direct failed, retrying without it: ${e.message}")
                try {
                    startCore(fallback)
                } catch (e2: Exception) {
                    Log.e(TAG, "start without Russia direct failed too: ${e2.message}", e2)
                    lastError.postValue(ServiceError.of(Alert.CreateService, e2.message))
                    stopAndAlert(Alert.CreateService, e2.message)
                    return
                }
                RussiaDirectRuntime.rolledBack(Application.application, e.message)
                routed = RussiaDirectRuntime.Prepared(fallback, "off (session: the start with it failed: ${e.message})", warn = true)
                content = fallback
                lastError.postValue(null)
            }
            logRussiaDirect(routed)
            logNetwork()

            if (commandServer.needWIFIState()) {
                WifiRules.inConfig = true // a rule set of the config has one
                val wifiPermission =
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        android.Manifest.permission.ACCESS_FINE_LOCATION
                    } else {
                        android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                    }
                if (!service.hasPermission(wifiPermission)) {
                    stopAndAlert(Alert.RequestLocationPermission)
                    return
                }
            }

            // The core runs, and the tunnel with it: connected. The user's pick of a server used to come first,
            // and on a busy TV the core answered it so late that the watchdog ended a VPN that already worked
            // (crash group 1807ed7fee, 88 reports from July to December 2026, all of them on arm). The core
            // starts with the server picked last by itself (cache.db), so there is mostly nothing to change.
            lastError.postValue(null)
            status.postValue(Status.Started)
            Thread({ restoreSavedServer() }, "restore-server").start()
            report(StartOutcome.Connected)
            SupportNotes.add("started")
            com.vpn4tv.app.utils.SessionJournal.vpn(true, "started")
            com.vpn4tv.app.utils.OwnTraffic.begin()
            fetchOutlineKeysAgain(profile.typed.path)
            // A report "Send to support" could not send goes now, if this start gave it a way.
            com.vpn4tv.app.utils.SupportReport.retryPendingLater(Application.application)

            // Run URLTest immediately so delays are available in UI
            Thread {
                try {
                    Thread.sleep(1500) // wait for connections to establish
                    val client = io.nekohasekai.libbox.Libbox.newStandaloneCommandClient()
                    client.urlTest("auto")
                    client.disconnect()
                    Log.d(TAG, "Initial URLTest triggered")
                } catch (e: Exception) {
                    Log.w(TAG, "Initial URLTest failed: ${e.message}")
                }
            }.start()
            withContext(Dispatchers.Main) {
                notification.show(lastProfileName, R.string.status_connected)
            }
            notification.start()

            // FakeDNS reachability self-heal. FakeDNS is default-on and rewrites
            // DNS for the whole tunnel; on a network/router where the fakeip
            // path is broken it silently kills connectivity for every app. If
            // the running config actually carries FakeDNS, probe a known-good
            // endpoint (YouTube generate_204) THROUGH the tunnel; if it's
            // unreachable, auto-disable FakeDNS and reload. Only ever disables
            // (never enables), so the worst case is reverting to the pre-feature
            // config — it cannot make connectivity worse.
            if (fakeDnsInConfig && !fakeDnsAutoDisabled) {
                Thread { runFakeDnsHealthCheck() }.start()
            }
            // The tun guard rejects connections the system won't name an owner
            // for; make sure it names ours, or drop the rule for the session.
            if (OutsideVpnGuard.inConfig(content)) OutsideVpnGuard.verifyAfterStart()
            RussiaDirectRuntime.onRunning(Application.application, routed)
            if (RussiaDirectRuntime.claimDnsCheck(routed)) Thread { runDnsRuHealthCheck() }.start()
        } catch (e: Exception) {
            stopAndAlert(Alert.StartService, e.message)
            return
        }
    }

    /**
     * Probe YouTube through the tunnel after connect; if unreachable while
     * FakeDNS is active, auto-disable FakeDNS and reload. Runs on its own
     * thread. One-shot per process via the fakeDnsAutoDisabled flag, so there
     * is no probe→reload→probe loop.
     */
    private fun runFakeDnsHealthCheck() {
        val mine = fakeDnsCheck.incrementAndGet()
        fun wanted() = mine == fakeDnsCheck.get() && !fakeDnsAutoDisabled && globalStatus.value == Status.Started
        try {
            Thread.sleep(3000) // let the tunnel + bridges settle
            if (!wanted()) return
            if (DeviceTime.wrong()) {
                // Every certificate is refused by such a clock, whatever the server and FakeDNS are like. The check
                // comes when the clock has been set (clockSet).
                Log.w(TAG, "FakeDNS health check put off: the device's clock is wrong")
                SupportNotes.add("check after the start: put off, the device's clock is wrong")
                return
            }

            // Test the fakeip/domain path first.
            if (probeReachableThroughTunnel(attempts = 3) { wanted() }) {
                Log.i(TAG, "FakeDNS health check OK — reachable through tunnel")
                return
            }
            if (!wanted()) return

            // The domain probe failed. Whether the proxy answers by address (a
            // TLS handshake with a stable anycast IP, no DNS, fakeip-independent)
            // only decides the words: FakeDNS goes off either way, as it did up
            // to 5.7.0, where the probe was a TCP connect that the tun's own
            // stack accepts, so it always said "the proxy answers" (report
            // BSVV84: a dead server). Keeping FakeDNS on for a "dead" that is
            // wrong (a bridge slower than the handshake's 5 s, an address the
            // server's network drops) would leave every site by name dead for
            // the session; turning it off for a dead server costs a reload and
            // FakeDNS's DNS bypass for the session (owner, 2026-12-03).
            val proxyAnswers = probeProxyAliveByIp()
            if (!wanted()) return
            if (proxyAnswers) {
                Log.w(TAG, "FakeDNS health check FAILED — proxy alive but fakeip path broken; auto-disabling FakeDNS and reloading")
                SupportNotes.add("fakedns: off for the session (the proxy answers, names through FakeDNS do not)")
            } else {
                Log.w(TAG, "FakeDNS health check: nothing answers by name or by address; FakeDNS off all the same")
                SupportNotes.add("check after the start: nothing answers through the tunnel, neither by name nor by address; fakedns: off for the session all the same")
                // What the device's networks and routes are at this moment (support case of 2026-11-21).
                NetworkWatch.tunnelDead()
            }
            fakeDnsAutoDisabled = true
            // Diagnostic breadcrumb (read by support / next-launch crash tag).
            Application.application
                .getSharedPreferences("session", android.content.Context.MODE_PRIVATE)
                .edit().putBoolean("fakeDns_auto_disabled", true).apply()
            if (globalStatus.value != Status.Started) return
            // Through the command server like every other reload: serviceReload
            // runs it after any start or reload in progress and merges it with
            // requests that come at the same time (ReloadGate). The server
            // itself does not order reloads.
            try {
                val client = io.nekohasekai.libbox.Libbox.newStandaloneCommandClient()
                try { client.serviceReload() } finally { client.disconnect() }
            } catch (e: Exception) {
                Log.w(TAG, "FakeDNS auto-disable reload failed: ${e.message}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "FakeDNS health check error: ${e.message}")
        }
    }

    /** What the clock says the device's start was, as of this service's start or the last time it was set. */
    private var clockZero = 0L

    /** Whether the config that runs has FakeDNS in it. */
    @Volatile
    private var fakeDnsInConfig = false

    /** The number of the newest [runFakeDnsHealthCheck]; an older one still going says nothing more. */
    private val fakeDnsCheck = java.util.concurrent.atomic.AtomicInteger()

    /**
     * The device's clock was set (main thread). By a day or more, it was wrong, and what the start found with it was
     * about the clock: no DoH answered the probe and every server failed its delay test, since no certificate was good,
     * and FakeDNS may have gone off. All of that is found out again.
     */
    private fun clockSet() {
        val before = clockZero
        clockZero = DeviceTime.zero()
        if (!DeviceTime.bigShift(before, clockZero)) return
        Log.i(TAG, DeviceTime.shiftWords(before, clockZero))
        SupportNotes.add(DeviceTime.shiftWords(before, clockZero))
        fakeDnsCheck.incrementAndGet()
        Thread({ startOverWithTheClockSet() }, "clock-set").start()
    }

    private fun startOverWithTheClockSet() {
        try {
            // Past the tunnel, as the probe at the app's start: dns-direct is asked there.
            com.vpn4tv.app.utils.DnsProber.probe(DefaultNetworkMonitor.defaultNetwork)
            val now = globalStatus.value
            if (now != Status.Started && now != Status.Starting) return
            fakeDnsAutoDisabled = false
            val client = io.nekohasekai.libbox.Libbox.newStandaloneCommandClient()
            try {
                client.serviceReload()
                Thread.sleep(1500) // as after a start: let the connections establish
                if (globalStatus.value == Status.Started) client.urlTest("auto")
            } finally {
                client.disconnect()
            }
            if (fakeDnsInConfig) runFakeDnsHealthCheck()
        } catch (e: Exception) {
            Log.w(TAG, "after the clock was set: ${e.message}")
        }
    }

    /**
     * "Russia direct" resolves Russian names at Yandex over TCP 53, outside
     * the tunnel. Where that port is closed (hotels, offices, some networks
     * abroad) Russian names would stop resolving. Ask for one through the
     * tunnel after connect; if dns-ru does not answer, our DNS rule resolves
     * through dns-direct for the session, and reload. Only ever falls back,
     * once per session.
     */
    private fun runDnsRuHealthCheck() {
        try {
            Thread.sleep(4000) // let the tunnel + bridges settle
            fun wanted() = !RussiaDirectRuntime.dnsRuFallback && globalStatus.value == Status.Started
            if (!wanted()) return
            if (RussiaDirectRuntime.probeDnsRu(attempts = 3) { wanted() }) {
                Log.i(TAG, "dns-ru health check OK")
                return
            }
            if (!wanted()) return
            // Whether the proxy answers by address only decides the words: the
            // fallback comes either way, as it did up to 5.7.0 (the probe was a
            // TCP connect the tun accepts, always "alive"). A wrong "dead" would
            // keep Russian names unresolved for the session; dns-direct for a
            // dead tunnel costs nothing (owner, 2026-12-03).
            if (!probeProxyAliveByIp()) {
                Log.w(TAG, "dns-ru health check: no answer, and the proxy does not answer by address either; falling back all the same")
                SupportNotes.add("check of the Russian DNS: no answer, nothing answers through the tunnel by address either; Russian names through dns-direct for the session all the same")
                NetworkWatch.tunnelDead()
            }
            if (!wanted()) return
            Log.w(TAG, "dns-ru health check FAILED — Russian names resolve through dns-direct this session; reloading")
            RussiaDirectRuntime.dnsRuFallback = true
            if (globalStatus.value != Status.Started) return
            try {
                val client = io.nekohasekai.libbox.Libbox.newStandaloneCommandClient()
                try { client.serviceReload() } finally { client.disconnect() }
            } catch (e: Exception) {
                Log.w(TAG, "dns-ru fallback reload failed: ${e.message}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "dns-ru health check error: ${e.message}")
        }
    }

    /**
     * Whether the proxy answers by address: a TLS handshake with a stable
     * anycast IP through the tunnel. By IP, so no DNS / fakeip involved.
     * Success on either IP = the selected outbound forwards. It sets the
     * words of the support notes only; the checks act the same either way
     * (a "no" here can be a slow bridge, so it must not hold a fix back).
     *
     * A handshake, not a connect: the tun's own stack accepts a TCP connection
     * before the core has reached any server, so a connect said "the proxy
     * answers" for a server that did not even resolve (report BSVV84 and the
     * emulator, 2026-12-02). The server's answer to the ClientHello comes from
     * the far end; whose certificate it is does not matter here.
     */
    private fun probeProxyAliveByIp(): Boolean {
        for (ip in listOf("1.1.1.1", "8.8.8.8")) {
            if (globalStatus.value != Status.Started) return false
            var sock: java.net.Socket? = null
            try {
                sock = java.net.Socket()
                sock.connect(java.net.InetSocketAddress(ip, 443), 5000)
                sock.soTimeout = 5000
                val tls = (javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory)
                    .createSocket(sock, ip, 443, true) as javax.net.ssl.SSLSocket
                sock = tls
                tls.startHandshake()
                return true
            } catch (e: javax.net.ssl.SSLHandshakeException) {
                // A certificate came and was not taken (a TV whose clock is off): the far end answered.
                if (generateSequence(e as Throwable) { it.cause }.any { it is java.security.cert.CertificateException }) return true
                Log.w(TAG, "proxy-alive probe $ip failed: ${e.message}")
            } catch (e: Exception) {
                Log.w(TAG, "proxy-alive probe $ip failed: ${e.message}")
            } finally {
                try { sock?.close() } catch (_: Exception) {}
            }
        }
        return false
    }

    /**
     * Hit YouTube's connectivity endpoint with a plain HttpURLConnection.
     * Deliberately NOT the libbox HTTP client: that one is used for
     * subscription fetching and dials on the underlying network (it would
     * bypass the tunnel and test nothing). Our app process's own sockets are
     * NOT protected, so with auto_route they traverse the TUN — the OS
     * resolves youtube.com through sing-box's DNS (→ fake IP under FakeDNS),
     * connects to the fake IP, the TUN captures it, sniff recovers the domain,
     * and the proxy resolves remotely. So this exercises the exact fakeip path
     * a real app uses. A transport failure (can't reach the fake IP) throws;
     * generate_204 returns 204 on success. Retries ride out the flaky first
     * seconds after a TV connects.
     */
    private fun probeReachableThroughTunnel(attempts: Int, wanted: () -> Boolean): Boolean {
        repeat(attempts) { i ->
            if (!wanted()) return false
            var conn: java.net.HttpURLConnection? = null
            try {
                conn = (java.net.URL("https://www.youtube.com/generate_204").openConnection()
                    as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 5000
                    readTimeout = 5000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "VPN4TV-healthcheck")
                }
                val code = conn.responseCode
                // Any real HTTP response means the fakeip path reached YouTube.
                if (code in 200..399) return true
                Log.w(TAG, "tunnel probe attempt ${i + 1}/$attempts: HTTP $code")
            } catch (e: Exception) {
                Log.w(TAG, "tunnel probe attempt ${i + 1}/$attempts failed: ${e.message}")
            } finally {
                conn?.disconnect()
            }
            if (i < attempts - 1) try { Thread.sleep(3000) } catch (_: InterruptedException) { return false }
        }
        return false
    }

    override fun serviceStop() {
        notification.close()
        status.postValue(Status.Starting)
        val pfd = fileDescriptor
        if (pfd != null) {
            pfd.close()
            fileDescriptor = null
        }
        closeService()
    }

    // Every reload request ends up here, on a command server thread: the
    // refresh buttons, the refresh at launch, the background worker, the
    // FakeDNS and tun-guard self-checks. They used to run side by side.
    override fun serviceReload() {
        runBlocking {
            if (!reloadGate.reload { watched(RELOAD_LIMIT_MS, "reload") { serviceReload0() } }) {
                Log.d(TAG, "serviceReload: already applied by a start or reload that began after the request")
            }
        }
    }

    /** Started, with a live command server: a reload has something to reload. */
    private fun reloadable(): Boolean =
        ::commandServer.isInitialized && !closing && globalStatus.value == Status.Started

    // A reload that fails after a stop has begun is not an error to show, and the
    // stop tears the service down itself.
    private suspend fun failReload(type: Alert, message: String? = null) {
        if (!reloadable()) {
            Log.w(TAG, "reload failed after a stop: ${type.name} — $message")
            return
        }
        stopAndAlert(type, message)
    }

    suspend fun serviceReload0() {
        // The request may have waited behind a start or another reload; the
        // service may be stopping or stopped by now.
        if (!reloadable()) {
            Log.w(TAG, "serviceReload skipped — service not running")
            return
        }
        // For support: a reload recreates the tun, and its failure stops the VPN ("stopped with an error"); without
        // this line the failure read as the start's (case of 2026-11-26: 40 s in a reload's tun).
        SupportNotes.add("reload")
        val selectedProfileId = Settings.selectedProfile
        if (selectedProfileId == -1L) {
            failReload(Alert.EmptyConfiguration)
            return
        }

        val profile = ProfileManager.get(selectedProfileId)
        if (profile == null) {
            failReload(Alert.EmptyConfiguration)
            return
        }

        val rawContent = File(profile.typed.path).readText()
        if (rawContent.isBlank()) {
            failReload(Alert.EmptyConfiguration)
            return
        }
        val base = try {
            applyConfigTransforms(rawContent)
        } catch (e: Exception) {
            failReload(Alert.CreateService, "proxy-mode rewrite: ${e.message}")
            return
        }
        // Bail if the service is being torn down — a reload landing concurrently
        // with stopService()/closeService() would hit a closed command server.
        if (!reloadable()) {
            Log.w(TAG, "serviceReload skipped — service not running")
            return
        }
        lastProfileName = profile.name
        // Bridges first: the new config may aim at a bridge the old one did not
        // have, or at one whose link changed. Unchanged bridges keep running.
        synchronized(bridgeLock) { outlineOutcomes = emptyList() }
        syncBridges(profile.typed.path)?.let { error ->
            failReload(Alert.CreateService, error)
            return
        }
        // Restarting a bridge takes time; check once more right before the core.
        if (!reloadable()) {
            Log.w(TAG, "serviceReload skipped — service not running")
            return
        }
        var routed = RussiaDirectRuntime.prepare(Application.application, base, selectedProfileId)
        // The check inside may have taken a moment.
        if (!reloadable()) {
            RussiaDirectRuntime.onStopped(Application.application)
            Log.w(TAG, "serviceReload skipped — service not running")
            return
        }
        try {
            startCore(routed.content)
        } catch (e: Exception) {
            // As in startService: without "Russia direct" once more, unless the
            // block was not in or the service is going away.
            val fallback = RussiaDirectRuntime.torrentsOnly(base, "session")
            if (reloadable() && restartForInternalStorage(e.message)) return
            if (routed.content == base || routed.content == fallback || !reloadable()) {
                RussiaDirectRuntime.onStopped(Application.application)
                failReload(Alert.CreateService, e.message)
                return
            }
            Log.w(TAG, "reload with Russia direct failed, retrying without it: ${e.message}")
            try {
                startCore(fallback)
            } catch (e2: Exception) {
                Log.e(TAG, "reload without Russia direct failed too: ${e2.message}", e2)
                RussiaDirectRuntime.onStopped(Application.application)
                failReload(Alert.CreateService, e2.message)
                return
            }
            RussiaDirectRuntime.rolledBack(Application.application, e.message)
            routed = RussiaDirectRuntime.Prepared(fallback, "off (session: the reload with it failed: ${e.message})", warn = true)
        }
        fakeDnsInConfig = routed.content.contains("\"dns-fakeip\"")
        logRussiaDirect(routed)
        logNetwork()
        // Keys the reload's Outline start could not fetch: again, through the tunnel.
        fetchOutlineKeysAgain(profile.typed.path)
        RussiaDirectRuntime.onRunning(Application.application, routed)
        if (RussiaDirectRuntime.claimDnsCheck(routed)) Thread { runDnsRuHealthCheck() }.start()

        if (commandServer.needWIFIState()) {
            WifiRules.inConfig = true // a rule set of the config has one
            val wifiPermission =
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    android.Manifest.permission.ACCESS_FINE_LOCATION
                } else {
                    android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                }
            if (!service.hasPermission(wifiPermission)) {
                failReload(Alert.RequestLocationPermission)
                return
            }
        }
    }

    // No SSH agent on Android; same answer as upstream SFA.
    override fun connectSSHAgent(): Int = -1

    override fun getSystemProxyStatus(): SystemProxyStatus? {
        val status = SystemProxyStatus()
        if (service is VPNService) {
            status.available = service.systemProxyAvailable
            status.enabled = service.systemProxyEnabled
        }
        return status
    }

    override fun setSystemProxyEnabled(isEnabled: Boolean) {
        serviceReload()
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun serviceUpdateIdleMode() {
        if (!::commandServer.isInitialized) return
        if (Application.powerManager.isDeviceIdleMode) {
            commandServer.pause()
        } else {
            commandServer.wake()
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun stopService() {
        if (status.value != Status.Started) return
        closing = true
        status.value = Status.Stopping
        if (receiverRegistered) {
            service.unregisterReceiver(receiver)
            receiverRegistered = false
        }
        notification.close()
        val watch = HangWatch(STOP_LIMIT_MS, "stop", onHang("stop"))
        GlobalScope.launch(Dispatchers.IO) {
            // Before the wait below: if the process dies meanwhile, boot must not
            // connect again what the user has just turned off.
            Settings.startedByUser = false
            // A start or reload already inside the core finishes there even when
            // the service is closed under it: a close while the core is closing
            // the old instance does nothing, and an instance closed during its
            // Start still brings up its tun. Nothing would close what it started,
            // and the device would keep a VPN with no tunnel behind it while the
            // app shows it stopped. Wait for it, then close what it left; a stop
            // that waits too long ends the process ([HangWatch]). A reload that
            // has not reached the core yet sees `closing` and stops short.
            reloadGate.awaitIdle()
            val pfd = fileDescriptor
            if (pfd != null) {
                pfd.close()
                fileDescriptor = null
            }
            DefaultNetworkMonitor.stop()
            NetworkWatch.stop()
            closeService()
            stopJournalLog()
            commandServer.apply {
                close()
//                Seq.destroyRef(refnum)
            }
            RussiaDirectRuntime.onStopped(Application.application)
            stopAllBridges()
            SupportNotes.add("stopped")
            com.vpn4tv.app.utils.SessionJournal.vpn(false, "stopped")
            withContext(Dispatchers.Main) {
                // Again: a start that finished while this stop waited shows it.
                notification.close()
                status.value = Status.Stopped
                service.stopSelf()
            }
            watch.end()
            // Without the VPN the app's own requests go out directly: a report
            // "Send to support" could not send through a dead tunnel goes now.
            com.vpn4tv.app.utils.SupportReport.retryPendingLater(Application.application)
        }
    }

    private suspend fun watched(limitMs: Long, what: String, block: suspend () -> Unit) {
        val watch = HangWatch(limitMs, what, onHang(what))
        try {
            block()
        } finally {
            watch.end()
        }
    }

    /**
     * The reload or the stop ([what]) hangs in the core: the process ends, and the tunnel with it, so the device has
     * its network back. After a reload, which nobody asked for, the app connects again by itself (StartAgain); after a
     * stop nothing does (startedByUser is off by then). What the threads and the core were doing goes to us first, past
     * the tunnel, for a limited time: the core may not answer at all.
     */
    private fun onHang(what: String): () -> Unit {
        // As it was before the stop forgets it.
        val network = DefaultNetworkMonitor.defaultNetwork
        val since = android.os.SystemClock.elapsedRealtime()
        return {
            val took = android.os.SystemClock.elapsedRealtime() - since
            Log.e(TAG, "$what still runs after $took ms: ending the process")
            val again = what == "reload" && Settings.startedByUser && StartAgain.ask(Application.application)
            SupportNotes.add("$what hung for ${took / 1000} s, the app ended its process" + if (again) " and connects again" else "")
            val open = { url: java.net.URL -> network?.openConnection(url) ?: url.openConnection() }
            val stacks = threadStacks() + "# vpn4tv watchdog attempt=0 attemptMs=$took processUptimeMs=-1 " +
                "attemptsLast60s=0 stage=$what-hang@${android.os.SystemClock.elapsedRealtime()}\n"
            val reports = listOf(
                Thread { com.vpn4tv.app.utils.CrashUpload.post(stacks, "", "hang-java", open = open) },
                Thread {
                    val dump = runCatching { io.nekohasekai.libbox.Libbox.debugGoroutineDump().value }.getOrNull()
                    if (dump != null) com.vpn4tv.app.utils.CrashUpload.post(dump, "", "hang", open = open)
                },
            ).onEach { it.isDaemon = true; it.start() }
            val until = android.os.SystemClock.elapsedRealtime() + HANG_REPORT_MS
            reports.forEach { it.join((until - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1)) }
            // Not the fault of the Russia direct block: its guard does not count this end.
            runCatching { RussiaDirectRuntime.onStopped(Application.application) }
            com.vpn4tv.app.utils.ExitReasons.markSelfRestart(Application.application)
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private fun threadStacks(): String {
        val sb = StringBuilder()
        for ((th, frames) in Thread.getAllStackTraces()) {
            sb.append('"').append(th.name).append("\" ").append(th.state).append('\n')
            for (f in frames) sb.append("\tat ").append(f).append('\n')
            sb.append('\n')
        }
        return sb.toString()
    }

    private fun closeService() {
        runCatching {
            commandServer.closeService()
        }.onFailure {
            commandServer.setError("android: close service: ${it.message}")
        }
    }

    /**
     * True when the core could not open its own file on external storage: its files go to internal storage from now
     * on, and the app ends its process, since a process keeps the folder it started with, and connects again by
     * itself (StartAgain).
     */
    private suspend fun restartForInternalStorage(error: String?): Boolean {
        if (CoreStorage.step(error) != CoreStorage.Step.Internal) return false
        Log.w(TAG, "the core cannot open its file on external storage, internal storage from the next launch on")
        SupportNotes.add("core file on external storage: ${com.vpn4tv.app.utils.LogPrivacy.redactLinks(error)}; internal storage from now on")
        CoreStorage.useInternal(Application.application)
        // Asked while this service still runs in the foreground, which lets Android start the other one.
        val again = StartAgain.ask(Application.application)
        stopAndAlert(
            Alert.CreateService, "$error (restarting with internal storage)",
            if (again) ServiceError.Reason.ConnectingAgain else ServiceError.Reason.Restarting,
        )
        // An alert forgets that the user wants the VPN; the app connects by itself in a moment.
        if (again) Settings.startedByUser = true
        kotlinx.coroutines.delay(2000)
        com.vpn4tv.app.utils.ExitReasons.markSelfRestart(Application.application)
        android.os.Process.killProcess(android.os.Process.myPid())
        return true
    }

    /** The core started or reloaded with [config]; [WifiRules] follows it first. */
    private fun startCore(config: String) {
        // Every start and reload tries all the servers: a refresh may have mended one the core refused before.
        var attempt = try {
            FakeAddresses.forStart(config)
        } catch (e: Exception) {
            Log.w(TAG, "the made-up addresses given out before are not kept: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
            config
        }
        var leftOut = 0
        var tell = false
        var renewed = false
        while (true) {
            WifiRules.inConfig = WifiRules.inText(attempt)
            BridgeCheck.ports = BridgeCheck.portsOf(attempt)
            lastConfig = attempt
            try {
                commandServer.startOrReloadService(attempt, overrideOptions())
                break
            } catch (e: Exception) {
                // Disconnect pressed meanwhile: not once more up only to go down.
                if (closing) throw e
                // Its own file on internal storage is damaged or held: once more with a new one.
                if (!renewed && CoreStorage.step(e.message) == CoreStorage.Step.Renew) {
                    renewed = true
                    if (CoreStorage.renew()) {
                        Log.w(TAG, "the core cannot open its file, making a new one: ${e.message}")
                        SupportNotes.add("core file: ${com.vpn4tv.app.utils.LogPrivacy.redactLinks(e.message)}; a new one made")
                        continue
                    }
                }
                // One server the core cannot set up used to end the whole start (report 3UAWQN): once more without it.
                val index = OutboundSkip.failedIndex(e.message) ?: throw e
                if (leftOut >= OutboundSkip.MAX) throw e
                val next = OutboundSkip.without(attempt, index) ?: throw e
                leftOut++
                Log.w(TAG, "the core refused one server, starting without it: ${OutboundSkip.reason(e.message)}")
                if (next.tag !in toldLeftOut) {
                    toldLeftOut = toldLeftOut + next.tag
                    SupportNotes.add("server left out: ${next.tag}: ${OutboundSkip.reason(e.message)}")
                    tell = true
                }
                attempt = next.config
            }
        }
        // Once the others do work, and once however many were left out.
        if (tell) com.vpn4tv.app.ui.AppMessages.post(com.vpn4tv.app.ui.AppMessage.ServerLeftOut)
    }

    /** Per-app routing for the tun, the same for a start, a reload and their retries. */
    private fun overrideOptions() = OverrideOptions().apply {
        autoRedirect = Settings.autoRedirect
        if (Settings.perAppProxyActive()) {
            val appList = Settings.getEffectivePerAppProxyList()
            if (Settings.getEffectivePerAppProxyMode() == Settings.PER_APP_PROXY_INCLUDE) {
                includePackage =
                    PlatformInterfaceWrapper.StringArray((appList + Application.application.packageName).iterator())
            } else {
                excludePackage =
                    PlatformInterfaceWrapper.StringArray((appList - Application.application.packageName).iterator())
            }
        }
    }

    /**
     * One line for support after every start and reload: whether "Russia
     * direct" is in and why not. Into the core's log too (the Logs screen),
     * after the start, since a start clears that log.
     */
    private fun logRussiaDirect(prepared: RussiaDirectRuntime.Prepared) = supportLine(prepared.line, prepared.warn)

    /**
     * After every start and reload, with the line above: the network the core
     * goes out by, the device's other networks and interfaces, and whether
     * the device gives the VPN's own connections a route (NetworkWatch).
     */
    private fun logNetwork() = NetworkWatch.afterStart()

    /** A line of the app's own for support: the system log, SupportNotes and the core's log (the Logs screen). */
    private fun supportLine(line: String, warn: Boolean) {
        if (warn) Log.w(TAG, line) else Log.i(TAG, line)
        SupportNotes.add(line)
        writeToCoreLog(line, warn)
    }

    private fun writeToCoreLog(line: String, warn: Boolean) {
        try {
            if (!::commandServer.isInitialized || closing) return
            // Level 3 (warn) either way: a release build's Logs screen keeps the
            // core's lines from warn up (CommandClient), and these are for
            // support. The text says INFO or WARN, which the screen goes by.
            commandServer.writeMessage(3, (if (warn) "WARN " else "INFO ") + line)
        } catch (t: Throwable) {
            Log.w(TAG, "line not written to the core log: ${t.message}")
        }
    }

    /** [reason]: what the user is told, when the caller knows it; otherwise read from [type] and [message]. */
    private suspend fun stopAndAlert(type: Alert, message: String? = null, reason: ServiceError.Reason? = null) {
        closing = true
        Log.e(TAG, "stopAndAlert: ${type.name} — ${com.vpn4tv.app.utils.LogPrivacy.redactLinks(message)}")
        SupportNotes.add("stopped with an error: ${type.name}: ${com.vpn4tv.app.utils.LogPrivacy.redactLinks(message)}")
        com.vpn4tv.app.utils.SessionJournal.vpn(false, "stopped with an error")
        lastError.postValue(ServiceError.of(type, message, reason))
        report(StartOutcome.Failed)
        Settings.startedByUser = false
        val pfd = fileDescriptor
        if (pfd != null) {
            pfd.close()
            fileDescriptor = null
        }
        DefaultNetworkMonitor.stop()
        NetworkWatch.stop()
        if (::commandServer.isInitialized) {
            closeService()
            stopJournalLog()
            commandServer.close()
        }
        RussiaDirectRuntime.onStopped(Application.application)
        stopAllBridges()
        withContext(Dispatchers.Main) {
            if (receiverRegistered) {
                service.unregisterReceiver(receiver)
                receiverRegistered = false
            }
            notification.close()
            binder.broadcast { callback ->
                callback.onServiceAlert(type.ordinal, message)
            }
            status.value = Status.Stopped
            service.stopSelf()
        }
        // As after a stop: without the VPN a report "Send to support" kept on the device has its way out.
        com.vpn4tv.app.utils.SupportReport.retryPendingLater(Application.application)
    }

    /**
     * Connect-hang backstop. The root cause of the boot-only connect hang was a
     * Libbox first-touch race (onCreate's setup coroutine vs BootReceiver's
     * auto-connect both booting the gomobile/Go runtime concurrently — a 50329
     * regression), now fixed by the awaitLibboxReady() gate before
     * startCommandServer. This watchdog stays as the safety net for ANY residual
     * stall anywhere in the start sequence: armed in onStartCommand BEFORE the
     * start coroutine, so it also covers startCommandServer (the earlier
     * placement inside startService never could). If Status.Starting persists for
     * StartAgain.limitMs (45 s, two minutes on a TV just switched on), snapshot the Java/Kotlin thread stacks (always works, no root —
     * pinpoints a Room/JNI/coroutine stall) AND the Go goroutines
     * (Libbox.debugGoroutineDump — pinpoints a sing-box-internal stall), upload
     * both (kind=hang-java / hang) so it's diagnosable from the field without
     * device access, then hard-reset — a wedged runtime can't be cleanly
     * reloaded, and a killed process beats an infinite spinner; next launch is
     * clean.
     */
    private fun armConnectWatchdog() {
        val attempt = connectAttempt.incrementAndGet()
        val armedAt = android.os.SystemClock.elapsedRealtime()
        synchronized(recentAttempts) {
            recentAttempts.addLast(armedAt)
            while (recentAttempts.size > 20) recentAttempts.removeFirst()
        }
        startStage = "armed"
        // More time on a TV that has just been switched on, where most of the starts it used to end began.
        val limit = StartAgain.limitMs(armedAt)
        Thread {
            try { Thread.sleep(limit) } catch (_: InterruptedException) { return@Thread }
            // A later connect re-armed the watchdog, so this Starting is not ours: that
            // attempt has its own watchdog. Without this check the oldest watchdog fired
            // 45 s after ITS connect and killed a newer attempt only seconds old — 13 of
            // the 24 hangs in the 2026-10-31 crash digest had more watchdogs still asleep.
            if (attempt != connectAttempt.get()) return@Thread
            if (globalStatus.value != Status.Starting) return@Thread // reached Started/Stopped
            Log.w(TAG, "Connect watchdog: stuck in Starting for ${limit / 1000} s — capturing stacks")
            val sp = Application.application.getSharedPreferences("session", Context.MODE_PRIVATE)
            val bridges = "xray=${if (sp.getBoolean("xray", false)) "Y" else "N"}" +
                " outline=${if (sp.getBoolean("outline", false)) "Y" else "N"}" +
                " wireproxy=${if (sp.getBoolean("wireproxy", false)) "Y" else "N"}"
            // 1) Java/Kotlin thread stacks — needs no root, always succeeds, and
            //    catches a hang in the Kotlin/JNI layer (Room write, the
            //    CommandServer.start JNI call, coroutine starvation) that a Go
            //    dump alone would miss. Upload it FIRST so it lands even if the
            //    Go dump below stalls on a wedged runtime.
            try {
                val stacks = threadStacks() + watchdogTrailer(attempt, armedAt)
                com.vpn4tv.app.utils.CrashUpload.upload(stacks, bridges, "hang-java")
            } catch (t: Throwable) {
                Log.w(TAG, "java stack dump failed: ${t.message}")
            }
            // 2) Go goroutines — pinpoints a sing-box-internal stall; runs last
            //    because runtime.Stack(all=true) can itself block if the Go
            //    runtime is wedged.
            try {
                val dump = io.nekohasekai.libbox.Libbox.debugGoroutineDump().value
                com.vpn4tv.app.utils.CrashUpload.upload(dump, bridges, "hang")
            } catch (t: Throwable) {
                Log.w(TAG, "goroutine dump failed: ${t.message}")
            }
            // One more try by the app itself, unless it has just made one; without it the user is told to connect.
            val again = StartAgain.ask(Application.application)
            SupportNotes.add("the start took over ${limit / 1000} s, the app ends its process" + if (again) " and connects once more" else "")
            lastError.postValue(
                ServiceError(
                    if (again) ServiceError.Reason.ConnectingAgain else ServiceError.Reason.Restarting,
                    "connect watchdog: still starting after ${limit / 1000} s, stage $startStage",
                ),
            )
            report(StartOutcome.Failed)
            status.postValue(Status.Stopped)
            // Give the UI + the upload thread a moment, then hard-reset the
            // wedged Go runtime.
            try { Thread.sleep(3000) } catch (_: InterruptedException) {}
            com.vpn4tv.app.utils.ExitReasons.markSelfRestart(Application.application)
            android.os.Process.killProcess(android.os.Process.myPid())
        }.apply { name = "connect-watchdog" }.start()
    }

    /**
     * One line after the thread list of the hang-java report (the analyzer's parser
     * skips it): which attempt, how long it ran, how old the process is, how many
     * connects in the last minute, and the last start stage it reached.
     */
    private fun watchdogTrailer(attempt: Int, armedAt: Long): String {
        val now = android.os.SystemClock.elapsedRealtime()
        val lastMinute = synchronized(recentAttempts) { recentAttempts.count { now - it < 60_000 } }
        val uptime = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            now - android.os.Process.getStartElapsedRealtime()
        } else {
            -1L
        }
        return "# vpn4tv watchdog attempt=$attempt attemptMs=${now - armedAt} processUptimeMs=$uptime " +
            "attemptsLast60s=$lastMinute stage=$startStage\n"
    }

    private fun markStage(name: String) {
        startStage = "$name@${android.os.SystemClock.elapsedRealtime()}"
    }

    /**
     * Never sticky: after its process ends, the VPN is brought back by RestartService (the reason is there), with
     * the restart after a kill on.
     */
    @OptIn(DelicateCoroutinesApi::class)
    internal fun onStartCommand(): Int {
        Log.d(TAG, "onStartCommand, status=${status.value}")
        if (status.value != Status.Stopped) {
            // A start asked for while a stop runs is dropped with the service,
            // but it came through startForegroundService, and the system takes
            // the app down if the service ends without entering the foreground.
            // The stop closes this notification when it ends.
            if (status.value == Status.Stopping) {
                notification.show(lastProfileName, R.string.status_disconnecting)
                // The status is shared by both service classes: a start of the
                // other one (the mode changed meanwhile) has no stop to close it.
                if (!closing) {
                    notification.close()
                    service.stopSelf()
                }
                return Service.START_NOT_STICKY
            }
            // Running or starting: a second start command (always-on VPN, RestartService while the user
            // connects) changes nothing here.
            armRestart()
            return Service.START_NOT_STICKY
        }
        runsAsProxy = service is ProxyService
        status.value = Status.Starting

        // Android 14 gives a foreground service only 5 seconds between
        // startForegroundService() and startForeground(). Our previous
        // code deferred startForeground() into the coroutine below,
        // which could miss the deadline on a loaded device and cause
        // ForegroundServiceDidNotStartInTimeException (seen on Xiaomi
        // TV Box S 2nd Gen / Android 14, 50103). Call immediately with
        // a placeholder notification; startService() updates the text
        // once the profile name is known.
        //
        // show() returns false when the system rejects the promotion
        // (boot temp-allowlist expired before our >10s cold start finished,
        // or FGS-type policy denial on multi-user firmware — vc50326
        // ServiceNotification.show crash clusters, 37 reports). Stop
        // cleanly: an unpromoted service gets killed anyway, and crashing
        // tells the user nothing. Do NOT route through stopAndAlert — it
        // clears startedByUser and would disable boot auto-connect forever.
        if (!notification.show("", R.string.status_connecting)) {
            lastError.value = ServiceError.of(
                Alert.StartService, "foreground start rejected by system", ServiceError.Reason.SystemRefused,
            )
            report(StartOutcome.Failed)
            status.value = Status.Stopped
            service.stopSelf()
            return Service.START_NOT_STICKY
        }

        clockZero = DeviceTime.zero()
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                service,
                receiver,
                IntentFilter().apply {
                    addAction(Action.SERVICE_CLOSE)
                    addAction(Intent.ACTION_TIME_CHANGED)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    }
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }

        // Arm the connect-hang watchdog HERE, before the async start runs — the
        // hang has been observed inside startCommandServer() (libbox
        // CommandServer.start), which executes before startService()/Box.Start,
        // so arming it inside startService() (as before) could never catch it.
        armConnectWatchdog()

        GlobalScope.launch(Dispatchers.IO) {
            Settings.startedByUser = true
            // Gate the first Libbox touch (CommandServer.start) on Application's
            // onCreate finishing its Libbox first-touch + setup. At boot both
            // coroutines race and concurrently first-touching the gomobile/Go
            // runtime deadlocks CommandServer.start on a minority of TVs — the
            // boot-only connect hang (50329 regression). The watchdog armed
            // above is the backstop if this ever times out.
            // As long as the watchdog may wait at most: a TV just switched on needs it, and a start that is given
            // up here is not tried again.
            if (!Application.awaitLibboxReady(StartAgain.LIMIT_JUST_ON_MS)) {
                Log.e(TAG, "Libbox setup not ready after ${StartAgain.LIMIT_JUST_ON_MS / 1000} s — aborting start")
                stopAndAlert(Alert.StartCommandServer, "Libbox init timeout")
                return@launch
            }
            markStage("command-server")
            try {
                startCommandServer()
            } catch (t: Throwable) {
                // catch Throwable, not Exception: a broken native-lib install
                // throws NoClassDefFoundError/UnsatisfiedLinkError (Errors),
                // which Exception wouldn't catch → the app crashed here on
                // Play split-misdelivery devices. Recognise it, mark broken so
                // HomeScreen guides reinstall, and stop cleanly instead.
                if (com.vpn4tv.app.utils.NativeLib.isLoadFailure(t)) {
                    com.vpn4tv.app.utils.NativeLib.markBroken(Application.application)
                    stopAndAlert(Alert.StartCommandServer, t.message ?: t.javaClass.simpleName,
                        ServiceError.Reason.InstallBroken)
                } else {
                    stopAndAlert(Alert.StartCommandServer, t.message)
                }
                return@launch
            }
            markStage("profile")
            startService()
        }
        armRestart()
        return Service.START_NOT_STICKY
    }

    /**
     * With the restart after a kill on, the service that brings the VPN back runs beside this one; the foreground
     * start lets Android start it. Off the main thread: the setting is read from storage, which another write may
     * hold for seconds on a TV (crash group 7e501d0c57, «not responding» in onStartCommand).
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun armRestart() {
        GlobalScope.launch(Dispatchers.IO) {
            if (status.value == Status.Starting || status.value == Status.Started) RestartService.sync(service)
        }
    }

    internal fun onBind(): IBinder = binder

    internal fun onDestroy() {
        binder.close()
        if (NetworkWatch.journal === networkJournal) NetworkWatch.journal = null
        // The VPN is off, so there is nothing to bring back after the process ends. Not when the other service
        // class has started meanwhile (the mode changed during a stop): its start has armed the restart.
        // Nor when this process is about to end and the VPN is to come back (StartAgain).
        if (status.value == Status.Stopped && !StartAgain.asked) RestartService.stop(service)
    }

    internal fun onRevoke() {
        // Android took the VPN away: another VPN app was turned on, or the VPN
        // was turned off in Android's settings. Without a word the screen just
        // says "Disconnected", and that looks like the app failed.
        if (status.value == Status.Started) lastError.value = ServiceError(ServiceError.Reason.Revoked)
        SupportNotes.add("the system took the VPN away: another VPN app, or the VPN turned off in Android's settings")
        com.vpn4tv.app.utils.SessionJournal.vpn(false, "taken away by the system")
        // The widget then opens the app to connect, until a tun comes up again.
        Settings.vpnPermissionSeen = false
        stopService()
    }

    internal fun sendNotification(notification: Notification) {
        val builder =
            NotificationCompat.Builder(service, notification.identifier).setShowWhen(false)
                .setContentTitle(notification.title).setContentText(notification.body)
                .setOnlyAlertOnce(true).setSmallIcon(R.drawable.ic_stat_vpn4tv)
                .setColor(ContextCompat.getColor(service, R.color.brand))
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
        if (!notification.subtitle.isNullOrBlank()) {
            builder.setContentInfo(notification.subtitle)
        }
        if (!notification.openURL.isNullOrBlank()) {
            builder.setContentIntent(
                PendingIntent.getActivity(
                    service,
                    0,
                    Intent(
                        service,
                        MainActivity::class.java,
                    ).apply {
                        setAction(Action.OPEN_URL).setData(Uri.parse(notification.openURL))
                        setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    },
                    ServiceNotification.flags,
                ),
            )
        }
        GlobalScope.launch(Dispatchers.Main) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Application.notification.createNotificationChannel(
                    NotificationChannel(
                        notification.identifier,
                        notification.typeName,
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
            }
            Application.notification.notify(notification.typeID, builder.build())
        }
    }


    override fun writeDebugMessage(message: String?) {
        Log.d("sing-box", message!!)
    }

    override fun triggerNativeCrash() {
        // Only used by diagnostic tooling. Intentionally a no-op.
    }

    private fun restoreSavedServer() {
        try {
            var saved = com.vpn4tv.app.ui.getSavedServer(Application.application) ?: return
            while (true) {
                Log.d(TAG, "Restoring saved server: $saved")
                val client = io.nekohasekai.libbox.Libbox.newStandaloneCommandClient()
                client.selectOutbound("select", saved)
                client.disconnect()
                // Connected is said before this now: the user may have picked another one meanwhile, and that
                // pick must not be undone by the one read before it.
                val now = com.vpn4tv.app.ui.getSavedServer(Application.application) ?: return
                if (now == saved) break
                saved = now
            }
            Log.d(TAG, "Restored server: $saved")

            // Verify it's reachable — urltest it after a delay
            Thread {
                try {
                    Thread.sleep(3000) // wait for connection to establish
                    val testClient = io.nekohasekai.libbox.Libbox.newStandaloneCommandClient()
                    testClient.urlTest("select")
                    testClient.disconnect()
                    // Check if server responded (will be reflected in next group update)
                } catch (e: Exception) {
                    Log.w(TAG, "Server test failed, resetting to auto: ${e.message}")
                    try {
                        val resetClient = io.nekohasekai.libbox.Libbox.newStandaloneCommandClient()
                        resetClient.selectOutbound("select", "auto")
                        resetClient.disconnect()
                        com.vpn4tv.app.ui.clearSavedServer(Application.application)
                    } catch (_: Exception) {}
                }
            }.start()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to restore server: ${e.message}")
        }
    }

    /**
     * Shared runtime config pipeline applied by BOTH startService and
     * serviceReload0 so a reload produces the same config as a fresh start
     * (previously serviceReload reloaded the raw file, silently dropping
     * proxy-mode / FakeDNS / probed-DNS / bypass-LAN — so e.g. a proxy-mode
     * user got the TUN config back on every auto-update reload).
     *
     * Order matters: probed-DNS first (rewrites servers), then FakeDNS strip
     * (removes the fakeip server/rules when off / proxy-mode / auto-disabled),
     * then proxy-mode rewrite OR bypass-LAN. Throws only on a fatal proxy-mode
     * rewrite failure; the caller stopAndAlerts.
     */
    // ── Bridges ────────────────────────────────────────────────────────────

    private val bridgeLock = Any()

    /**
     * The sidecar each running bridge was started from, by kind, as it reads
     * on disk (outline: after its dynamic keys were resolved and written back).
     * Lets a reload restart only the bridges whose sidecar changed.
     */
    private val runningBridgeSidecars = mutableMapOf<String, String>()

    /**
     * What the last Outline start in syncBridges made of the dynamic keys (empty
     * when it did not start the Outline bridge). Read by the start and the
     * reload right after syncBridges.
     */
    private var outlineOutcomes: List<com.vpn4tv.app.outline.OutlineDynamicKeys.Outcome> = emptyList()

    /**
     * Bumped by every start and every stop of all the bridges: a key fetched
     * again after a start is not used once the bridges it was meant for are gone.
     */
    @Volatile private var bridgeSession = 0

    /**
     * The core's tags of the TrustTunnel servers by the port of their bridge
     * endpoint, of the profile the bridges were last brought in line with.
     */
    @Volatile private var ttTags: Map<Int, String> = emptyMap()

    /** A TrustTunnel server is probed again as soon as its client has connected. */
    private val connectedProbes = ConnectedProbes(
        schedule = { delayMs, action ->
            probeTimer.schedule(action, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        },
        probe = ::askDelayProbe,
    )

    private fun bridgeSidecars(profilePath: String) = listOf(
        "xray" to File(com.vpn4tv.app.converter.ConfigGenerator.xraySidecarPath(profilePath)),
        "outline" to File(com.vpn4tv.app.converter.ConfigGenerator.outlineSidecarPath(profilePath)),
        "wireproxy" to File(com.vpn4tv.app.converter.ConfigGenerator.wgSidecarPath(profilePath)),
        "olcrtc" to File(com.vpn4tv.app.converter.ConfigGenerator.olcrtcSidecarPath(profilePath)),
        "trusttunnel" to File(com.vpn4tv.app.converter.ConfigGenerator.ttSidecarPath(profilePath)),
        // Android 6: the parser leaves these servers out, the files an older version saved still have them, and their
        // library's refusal ended the start. Their outbounds then lead nowhere, and «auto» goes past them.
    ).filter { (kind, _) -> kind != "trusttunnel" || com.vpn4tv.app.trusttunnel.TrustTunnelBridge.isSupported }

    /**
     * Bring the bridges in line with the profile's sidecars: start the new
     * ones, restart the changed ones, stop the ones the profile no longer has.
     * A bridge whose sidecar did not change keeps running — its connections,
     * and olcRTC's slow WebRTC session, survive a reload that is not about it.
     *
     * Returns null on success. A bridge that does not start is left out while
     * the profile has other servers ([BridgeServers]); without them every
     * bridge is stopped and the result is "kind: message", for the alert.
     */
    private fun syncBridges(profilePath: String): String? = synchronized(bridgeLock) {
        // Of the profile now given, whether or not its TrustTunnel bridge is restarted below.
        ttTags = ttOutboundTags(profilePath)
        val sidecars = bridgeSidecars(profilePath).associate { (kind, file) -> kind to (if (file.exists()) file.readText() else null) }
        val failed = mutableSetOf<String>()
        for ((kind, file) in bridgeSidecars(profilePath)) {
            val text = sidecars[kind]
            if (text == runningBridgeSidecars[kind]) continue
            try {
                if (text == null) {
                    Log.d(TAG, "Stopping the $kind bridge: the profile no longer has it")
                    stopBridge(kind)
                    runningBridgeSidecars.remove(kind)
                } else {
                    Log.d(TAG, "Starting the $kind bridge from ${file.name}")
                    // Not remembered when it did not start, so the next sync tries again.
                    val started = startBridge(kind, file, text)
                    if (started != null) runningBridgeSidecars[kind] = started else runningBridgeSidecars.remove(kind)
                }
            } catch (e: Exception) {
                val reason = com.vpn4tv.app.utils.LogPrivacy.error(e)
                failed += kind
                if (BridgeServers.othersLeft(File(profilePath).readText(), sidecars, failed)) {
                    supportLine("the $kind bridge did not start, its servers are left out: $reason", true)
                    // Not remembered, so the next sync tries again.
                    stopBridge(kind)
                    runningBridgeSidecars.remove(kind)
                    continue
                }
                Log.e(TAG, "$kind bridge failed to start: $reason")
                stopAllBridgesLocked()
                return "$kind: ${e.message}"
            }
        }
        null
    }

    /**
     * Start one bridge (a start replaces a running one). Returns the sidecar
     * text to remember, or null when there was nothing to start: an Outline
     * sidecar whose every key is still unknown (OutlineDynamicKeys.dropUnresolved).
     * The old bridge of that kind is stopped then, and the tunnel goes on without it.
     */
    private fun startBridge(kind: String, file: File, text: String): String? = when (kind) {
        "xray" -> {
            com.vpn4tv.app.xray.XrayBridge.start(service.applicationContext, BridgeAuth.applyToXray(text))
            text
        }
        "outline" -> {
            // Dynamic keys (ssconf://) are fetched now, not at import: the
            // provider rotates servers behind them.
            val resolution = com.vpn4tv.app.outline.OutlineDynamicKeys.resolveAndPersist(file)
            outlineOutcomes = resolution.outcomes
            resolution.outcomes.forEach { supportLine(outlineKeyLine(it, again = false), it.state != OutlineKeyState.FETCHED) }
            startOutline(resolution.sidecar)
        }
        "wireproxy" -> {
            com.vpn4tv.app.wireproxy.WgBridge.start(BridgeDns.applyToEndpoints(BridgeAuth.applyToEndpoints(text)))
            text
        }
        "olcrtc" -> {
            // Not in the 32-bit libbox: say so, rather than a bare start error.
            if (!com.vpn4tv.app.olcrtc.OlcrtcBridge.isAvailable()) {
                throw IllegalStateException("olcRTC is not available on this device (32-bit build)")
            }
            com.vpn4tv.app.olcrtc.OlcrtcBridge.start(BridgeAuth.applyToEndpoints(text))
            text
        }
        "trusttunnel" -> {
            // Upstream sockets go through VpnService.protect; in proxy mode
            // there is no VPN and nothing to protect against.
            val vpn = service as? android.net.VpnService
            connectedProbes.reset()
            com.vpn4tv.app.trusttunnel.TrustTunnelBridge.start(
                BridgeAuth.applyToEndpoints(text),
                protect = { fd -> vpn?.protect(fd) ?: true },
                // The core may have asked this server before its client was
                // connected, and was refused: see ConnectedProbes.
                onConnected = { port -> ttTags[port]?.let(connectedProbes::connected) },
            )
            text
        }
        else -> throw IllegalArgumentException("unknown bridge $kind")
    }

    private fun ttOutboundTags(profilePath: String): Map<Int, String> = try {
        if (File(com.vpn4tv.app.converter.ConfigGenerator.ttSidecarPath(profilePath)).exists()) {
            ConnectedProbes.tagsByPort(File(profilePath).readText(), com.vpn4tv.app.trusttunnel.TrustTunnelBridge.SOCKS_HOST)
        } else {
            emptyMap()
        }
    } catch (e: Exception) {
        Log.w(TAG, "TrustTunnel servers of the profile not read: ${e.message}")
        emptyMap()
    }

    /**
     * Asks the core to probe the server [tag] alone, as the Servers screen
     * does for a group. False, or an exception, when the core did not take
     * the request: it has not started yet or is reloading.
     */
    private fun askDelayProbe(tag: String): Boolean {
        if (closing || !::commandServer.isInitialized) return false
        val client = io.nekohasekai.libbox.Libbox.newStandaloneCommandClient()
        try {
            client.urlTest(tag)
        } finally {
            try {
                client.disconnect()
            } catch (_: Exception) {
            }
        }
        Log.i(TAG, "TrustTunnel: a server's client has connected, the core probes its delay again")
        return true
    }

    /**
     * The Outline bridge from a sidecar whose dynamic keys are resolved. Returns
     * the sidecar to remember, or null when no endpoint has a key: an endpoint
     * with no key yet would be a direct dialer in the core.
     */
    private fun startOutline(resolved: String): String? {
        val usable = com.vpn4tv.app.outline.OutlineDynamicKeys.dropUnresolved(resolved)
        if (usable == null) {
            Log.w(TAG, "No Outline key yet: the outline bridge is left out until one comes")
            stopBridge("outline")
            return null
        }
        // Credentials in memory only — resolveAndPersist writes the sidecar
        // back, and the pair must never land on disk. The DNS servers too:
        // the bridge resolves its server by name with them, out of the tun.
        com.vpn4tv.app.outline.OutlineBridge.start(BridgeDns.applyToEndpoints(BridgeAuth.applyToEndpoints(usable)))
        return resolved
    }

    /**
     * The line support reads about one dynamic key; the port is the one the
     * core's errors name ("dial tcp 127.0.0.127:<port>: connection refused").
     * [again]: the fetch after the start, which goes the way the app's own
     * connections go then (through the tunnel, unless per-app settings leave
     * the app out of it).
     */
    private fun outlineKeyLine(outcome: com.vpn4tv.app.outline.OutlineDynamicKeys.Outcome, again: Boolean): String {
        val head = "outline key from ${outcome.host} (port ${outcome.port})" + if (again) ", again after the start" else ""
        return when (outcome.state) {
            OutlineKeyState.FETCHED -> "$head: fetched" + if (outcome.changed) ", a new one" else ""
            OutlineKeyState.KEPT -> "$head: not fetched (${outcome.reason}), the last one that worked is used"
            OutlineKeyState.NONE -> "$head: not fetched (${outcome.reason}), none ever was: this server is left out"
        }
    }

    /**
     * The verdict of OutlineKeyCheck on a start: null to go on, or what to stop
     * with. [config] is the core's config without "Russia direct".
     */
    private fun outlineStartVerdict(config: String): Pair<ServiceError.Reason, String>? {
        val none = synchronized(bridgeLock) { outlineOutcomes }.filter { it.state == OutlineKeyState.NONE }
        if (none.isEmpty()) return null
        val saved = com.vpn4tv.app.ui.getSavedServer(Application.application)
        val verdict = OutlineKeyCheck.verdict(config, none.map { it.port }.toSet(), saved)
        val detail = none.joinToString("; ") { "outline key from ${it.host} (port ${it.port}): not fetched (${it.reason})" }
        return when (verdict) {
            OutlineKeyCheck.Verdict.GO_ON -> null
            OutlineKeyCheck.Verdict.NO_OTHER_SERVER -> ServiceError.Reason.OutlineKeyNotFetched to detail
            OutlineKeyCheck.Verdict.PICK_ANOTHER -> {
                // Servers are chosen only with the VPN on, and it cannot come up
                // on this one: the next start goes on "Auto", as a start does
                // when the chosen server fails its test (restoreSavedServer).
                com.vpn4tv.app.ui.clearSavedServer(Application.application)
                ServiceError.Reason.OutlineKeyPickAnother to detail
            }
        }
    }

    /**
     * The keys that did not come before the start, fetched again once the VPN
     * is up: the app's own connections go through the tunnel then, out through
     * the server in use, and a key host blocked on the user's network is often
     * reachable from there. A key that comes is written to the sidecar and the
     * Outline bridge restarts with it; the core needs no reload, the socks
     * outbound's port is the same. Not in proxy mode: there the app's
     * connections go the same way as before the start.
     */
    private fun fetchOutlineKeysAgain(profilePath: String) {
        if (service !is android.net.VpnService) return
        val ports = synchronized(bridgeLock) { outlineOutcomes }
            .filter { it.state != OutlineKeyState.FETCHED }
            .map { it.port }
            .toSet()
        if (ports.isEmpty()) return
        val session = bridgeSession
        Thread({
            var left = ports
            for (pause in OUTLINE_AGAIN_PAUSES_MS) {
                try {
                    Thread.sleep(pause) // the first: "auto" has tested its servers
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (session != bridgeSession) return@Thread
                val file = File(com.vpn4tv.app.converter.ConfigGenerator.outlineSidecarPath(profilePath))
                val before = try {
                    file.readText()
                } catch (_: Exception) {
                    return@Thread
                }
                val resolution = com.vpn4tv.app.outline.OutlineDynamicKeys.resolve(
                    before, onlyPorts = left,
                    waitWithEarlierMs = com.vpn4tv.app.outline.OutlineDynamicKeys.WAIT_WITHOUT_EARLIER_MS,
                )
                if (session != bridgeSession) return@Thread
                resolution.outcomes.forEach { supportLine(outlineKeyLine(it, again = true), it.state != OutlineKeyState.FETCHED) }
                if (resolution.sidecar != before) restartOutline(file, before, resolution.sidecar, session)
                left = left - resolution.outcomes.filter { it.state == OutlineKeyState.FETCHED }.map { it.port }.toSet()
                if (left.isEmpty()) return@Thread
            }
        }, "outline-key-again").apply { isDaemon = true }.start()
    }

    private fun restartOutline(file: File, before: String, resolved: String, session: Int) = synchronized(bridgeLock) {
        // A stop, a new start, or a reload that rewrote the sidecar since the
        // fetch began: these keys are not for the bridges running now.
        if (session != bridgeSession || closing) return@synchronized
        val now = try {
            file.readText()
        } catch (_: Exception) {
            return@synchronized
        }
        if (now != before) return@synchronized
        com.vpn4tv.app.outline.OutlineDynamicKeys.persist(file, resolved)
        try {
            val started = startOutline(resolved)
            if (started != null) runningBridgeSidecars["outline"] = started else runningBridgeSidecars.remove("outline")
            supportLine("outline bridge restarted with the keys fetched after the start", false)
        } catch (e: Exception) {
            // The bridge was stopped by the failed start: its servers are refused, as before the fetch.
            runningBridgeSidecars.remove("outline")
            supportLine("outline bridge did not restart: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}", true)
            return@synchronized
        }
        // The servers' delays on the list: the one that came back is tested now.
        Thread {
            try {
                val client = io.nekohasekai.libbox.Libbox.newStandaloneCommandClient()
                client.urlTest("auto")
                client.disconnect()
            } catch (e: Exception) {
                Log.w(TAG, "URLTest after the Outline restart failed: ${e.message}")
            }
        }.start()
    }

    private fun stopBridge(kind: String) {
        when (kind) {
            "xray" -> com.vpn4tv.app.xray.XrayBridge.stop()
            "outline" -> com.vpn4tv.app.outline.OutlineBridge.stop()
            "wireproxy" -> com.vpn4tv.app.wireproxy.WgBridge.stop()
            "olcrtc" -> com.vpn4tv.app.olcrtc.OlcrtcBridge.stop()
            "trusttunnel" -> {
                connectedProbes.reset()
                com.vpn4tv.app.trusttunnel.TrustTunnelBridge.stop()
            }
        }
    }

    private fun stopAllBridges() = synchronized(bridgeLock) { stopAllBridgesLocked() }

    private fun stopAllBridgesLocked() {
        com.vpn4tv.app.xray.XrayBridge.stop()
        com.vpn4tv.app.outline.OutlineBridge.stop()
        com.vpn4tv.app.wireproxy.WgBridge.stop()
        com.vpn4tv.app.olcrtc.OlcrtcBridge.stop()
        connectedProbes.reset()
        com.vpn4tv.app.trusttunnel.TrustTunnelBridge.stop()
        runningBridgeSidecars.clear()
        bridgeSession++
    }

    private fun applyConfigTransforms(raw: String): String {
        var content = raw
        // Probed DNS: the generated config has ConfigGenerator's defaults, but
        // the ISP may block those; DnsProber found which DoH/UDP actually work.
        try {
            content = injectProbedDns(content)
        } catch (e: Exception) {
            Log.w(TAG, "DNS injection failed, using config defaults: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
        }
        // Pre-resolved hosts: resolve every outbound hostname through the
        // app-level DoH fallback chain (Quad9→AdGuard→Google→CF) and pin the
        // answers into the config, so urltest/connect never depend on any
        // single runtime resolver being unblocked (2026-07: RKN killed
        // Google+CF DoH the same day — dns-direct alone is a single point
        // of failure). sing-box itself has no DNS-server failover.
        try {
            content = injectResolvedHosts(content)
        } catch (e: Exception) {
            Log.w(TAG, "Hosts pre-resolution failed, keeping config as-is: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
        }
        // FakeDNS off-switch: user toggle off, proxy mode (no TUN to map fake
        // IPs back), or the post-connect health check auto-disabled it because
        // the fakeip path is broken on this network.
        if (!Settings.fakeDns || proxyMode || fakeDnsAutoDisabled) {
            try {
                content = stripFakeDns(content)
            } catch (e: Exception) {
                Log.w(TAG, "FakeDNS strip failed, keeping config as-is: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
            }
        }
        if (proxyMode) {
            // Swap TUN for a SOCKS5 listener; may throw → fatal (caller alerts).
            content = rewriteConfigForProxyMode(content)
        } else {
            if (Settings.bypassLan) {
                try {
                    content = injectBypassLanRule(content)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to inject bypass-lan rule: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
                }
            }
            // The device's own time requests go past the tunnel: DeviceTime says why.
            try {
                content = DeviceTime.applyTo(content, DeviceTime.systemServers(Application.application))
            } catch (e: Exception) {
                Log.w(TAG, "the time requests stay in the tunnel: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
            }
            // Apps outside the VPN must not get in through the tun; the rule
            // goes first, ahead of the sniff/hijack-dns prelude.
            content = OutsideVpnGuard.applyToSingbox(content)
        }
        // Bridge inbounds want a password now (see BridgeAuth). Both the start
        // and the reload path come through here, with the same per-process pair.
        content = BridgeAuth.applyToSingbox(content)
        // The core's own list of root certificates: Android's takes a busy TV seconds (CoreRoots).
        try {
            content = CoreRoots.applyTo(content)
        } catch (e: Exception) {
            Log.w(TAG, "the core's own roots not set: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
        }
        // The core's log level of this build (warn in release: no line per
        // connection naming the site). Saved configs keep the generator's info.
        try {
            content = com.vpn4tv.app.utils.LogPrivacy.applyCoreLevel(content, com.vpn4tv.app.BuildConfig.DEBUG)
        } catch (e: Exception) {
            Log.w(TAG, "log level not set: ${com.vpn4tv.app.utils.LogPrivacy.error(e)}")
        }
        return content
    }

    /**
     * Replace the TUN inbound in the generated sing-box config with a plain
     * SOCKS5 listener on 127.0.0.1:12334 for proxy mode. Also strips the
     * auto-route/sniff bits and any route rule referencing `tun-in`, because
     * without a TUN those rules either no-op or fail validation.
     */
    private fun rewriteConfigForProxyMode(jsonText: String): String {
        val root = org.json.JSONObject(jsonText)

        // Swap inbounds[] for a single SOCKS5 listener on loopback. Sniffing
        // is NOT set on the inbound — sing-box 1.13+ removed legacy inbound
        // fields; the generated route already has an `{action: "sniff"}`
        // rule at the top that applies to every inbound.
        val newInbounds = org.json.JSONArray().apply {
            put(org.json.JSONObject().apply {
                put("type", "socks")
                put("tag", "socks-in")
                put("listen", "127.0.0.1")
                put("listen_port", ServiceMode.PROXY_PORT)
            })
        }
        root.put("inbounds", newInbounds)

        // Drop route rules that only make sense with a TUN inbound.
        root.optJSONObject("route")?.let { route ->
            val oldRules = route.optJSONArray("rules") ?: return@let
            val keptRules = org.json.JSONArray()
            for (i in 0 until oldRules.length()) {
                val rule = oldRules.getJSONObject(i)
                // Rules that target or reference the tun inbound by tag
                // become dangling in proxy mode; drop them.
                val inbound = rule.optString("inbound", "")
                if (inbound == "tun-in") continue
                keptRules.put(rule)
            }
            route.put("rules", keptRules)
        }

        return root.toString()
    }

    /**
     * Insert a route rule sending private destinations (RFC1918, link-local,
     * ULA, multicast) to "direct", so LAN traffic stays on the underlying
     * network. The FakeDNS ranges are carved out: fc00::/18 lies inside ULA,
     * and an app may still hold a fake address from an earlier session after
     * FakeDNS was turned off and nothing maps it back. Sent direct it can
     * only fail on the LAN ("network is unreachable"); through the proxy the
     * server recovers the domain from the request.
     * The rule is placed *after* the leading sniff and hijack-dns rules so
     * DNS still goes through the tunnel, but *before* the UDP reject rule of
     * profiles made only of TCP-only bridges, so LAN UDP still goes direct.
     * Idempotent: checks for an existing ip_is_private rule (plain or inside
     * a logical rule) and returns the config unchanged if one is present.
     */
    private fun injectBypassLanRule(jsonText: String): String {
        val root = org.json.JSONObject(jsonText)
        val route = root.optJSONObject("route") ?: return jsonText
        val oldRules = route.optJSONArray("rules") ?: return jsonText

        // Already there? No-op.
        fun isPrivateRule(rule: org.json.JSONObject?): Boolean = rule != null &&
            (rule.optBoolean("ip_is_private", false) ||
                rule.optJSONArray("rules")?.let { sub -> (0 until sub.length()).any { isPrivateRule(sub.optJSONObject(it)) } } == true)
        for (i in 0 until oldRules.length()) {
            if (isPrivateRule(oldRules.getJSONObject(i))) return jsonText
        }

        val fakeRanges = org.json.JSONArray()
            .put(com.vpn4tv.app.converter.ConfigGenerator.FAKEIP_INET4_RANGE)
            .put(com.vpn4tv.app.converter.ConfigGenerator.FAKEIP_INET6_RANGE)
        val bypassRule = org.json.JSONObject().apply {
            put("type", "logical")
            put("mode", "and")
            put("rules", org.json.JSONArray().apply {
                put(org.json.JSONObject().put("ip_is_private", true))
                put(org.json.JSONObject().put("ip_cidr", fakeRanges).put("invert", true))
            })
            put("action", "route")
            put("outbound", "direct")
        }

        // Rebuild rules as [leading action prelude] + [bypass] + [rest].
        // The prelude contains action-only rules (sniff, hijack-dns) that
        // set up state for subsequent matching; bypass goes immediately
        // after them so LAN traffic is diverted before any outbound rules
        // can route it through a proxy.
        val rebuilt = org.json.JSONArray()
        var placed = false
        for (i in 0 until oldRules.length()) {
            val rule = oldRules.getJSONObject(i)
            if (!placed) {
                val action = rule.optString("action", "")
                val isPrelude = action == "sniff" || action == "hijack-dns"
                if (!isPrelude) {
                    rebuilt.put(bypassRule)
                    placed = true
                }
            }
            rebuilt.put(rule)
        }
        if (!placed) rebuilt.put(bypassRule)
        route.put("rules", rebuilt)

        return root.toString()
    }

    /**
     * Removes everything ConfigGenerator emitted for FakeDNS: the fakeip
     * server, the HTTPS/SVCB-reject and A/AAAA-fakeip DNS rules, and the
     * whole experimental.cache_file block (it exists solely to persist
     * fakeip mappings — removing it entirely restores pre-feature behavior,
     * including not creating cache.db on multi-user TVs with broken
     * externals). Queries then fall through to dns-remote like before the
     * feature existed.
     *
     * COUPLED to ConfigGenerator.buildDns: the reject-rule predicate below
     * matches the exact query_type set generated there. Any new DNS reject
     * rule with a query_type must be excluded from this match.
     */
    private fun stripFakeDns(jsonText: String): String {
        val root = org.json.JSONObject(jsonText)
        val dns = root.optJSONObject("dns") ?: return jsonText
        dns.optJSONArray("servers")?.let { servers ->
            for (i in servers.length() - 1 downTo 0) {
                if (servers.getJSONObject(i).optString("tag") == "dns-fakeip") servers.remove(i)
            }
        }
        dns.optJSONArray("rules")?.let { rules ->
            for (i in rules.length() - 1 downTo 0) {
                val rule = rules.getJSONObject(i)
                val isFakeipRule = rule.optString("server") == "dns-fakeip"
                val queryTypes = rule.optJSONArray("query_type")?.let { qt ->
                    (0 until qt.length()).map { qt.optString(it) }.toSet()
                }
                val isHttpsReject = rule.optString("action") == "reject" &&
                    queryTypes == setOf("HTTPS", "SVCB")
                if (isFakeipRule || isHttpsReject) rules.remove(i)
            }
        }
        root.optJSONObject("experimental")?.let { experimental ->
            experimental.remove("cache_file")
            if (experimental.length() == 0) root.remove("experimental")
        }
        return root.toString()
    }

    /**
     * dns-direct, the server asked past the tunnel, becomes the one that [DnsProber] found to work on this
     * network. If the probe has not finished (unlikely: it runs at app start), the config's own stays.
     *
     * dns-remote is NOT touched: it goes through the tunnel and comes out at the VPN server, where the DoH
     * of the config answers whatever the user's own network blocks. Until 5.8.4 it followed the probe too,
     * and a probe that found no DoH (an app started with no network yet) left it on plain DNS over TCP to the
     * first plain server that answered, Quad9, for as long as the process lived. Quad9 limits such queries by
     * source address, and through the tunnel that address is the VPN server's, shared by all its users: the
     * names of UDP flows stopped resolving («dns: lookup failed … read response: EOF», report 3HMEZK,
     * 2026-12-26: 84 % of plain TCP queries to 9.9.9.9 from a node went unanswered, none of those to 8.8.8.8),
     * so QUIC video did not load while the delay test and pages over TCP were fine.
     */
    private fun injectProbedDns(jsonText: String): String {
        val root = org.json.JSONObject(jsonText)
        val servers = root.optJSONObject("dns")?.optJSONArray("servers") ?: return jsonText
        val probed = com.vpn4tv.app.utils.DnsProber.result
        if (probed == null) {
            Log.w(TAG, "DNS probe not ready yet, keeping config defaults")
        } else {
            Log.i(TAG, "DNS probe result: doh=${probed.dohUrl} udp=${probed.udpServer} doh-ip=${probed.dohIp}")
        }
        // The words are for "Send to support": what the core is given, whichever branch ran.
        dnsInUse = com.vpn4tv.app.utils.DnsProber.applyTo(servers, probed)
        Log.i(TAG, "DNS: $dnsInUse")
        return root.toString()
    }

    /** The start's line about the server names; a line that cannot be made must not cost the pins. */
    private fun noteServerNames(root: org.json.JSONObject, how: Map<String, String>) {
        try {
            SupportNotes.add(ServerNames.startLine(root, how))
        } catch (e: Exception) {
            Log.w(TAG, "server names line not made: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Pre-resolve every outbound server hostname through the app-level DoH
     * fallback chain ([HwidService.preResolveHosts]: Quad9 → AdGuard → Google
     * → Cloudflare, wireformat+JSON, asked again on every start, the last
     * known answer when the chain is silent) and pin
     * the answers into the config as a sing-box `hosts` DNS server:
     *
     *   servers += {type: "hosts", tag: "dns-hosts", predefined: {host: [ips]}}
     *   rules   =  [{domain: [hosts...], server: "dns-hosts"}] + old rules
     *
     * The rule is scoped to exactly the resolved names and inserted FIRST, so
     * it wins over the `outbound: any → dns-direct` rule for those names while
     * everything else keeps today's path. If nothing resolves (total DoH
     * blackout, first run offline), the config is returned unchanged — the
     * runtime dns-direct path still applies.
     *
     * Runs on the service-start thread (network is fine here — the inline
     * subscription recovery above does HTTP on the same path).
     */
    private fun injectResolvedHosts(jsonText: String): String {
        val root = org.json.JSONObject(jsonText)
        val dns = root.optJSONObject("dns") ?: return jsonText
        val outbounds = root.optJSONArray("outbounds") ?: return jsonText

        val ipRe = Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")
        val hosts = mutableListOf<String>()
        for (i in 0 until outbounds.length()) {
            val server = outbounds.getJSONObject(i).optString("server", "")
            if (server.isBlank() || server.contains(':') || server.matches(ipRe)) continue
            if (server == "localhost") continue
            hosts.add(server)
        }
        if (hosts.isEmpty()) {
            noteServerNames(root, emptyMap())
            return jsonText
        }

        val how = HashMap<String, String>()
        // A reload while the tunnel is up asks past it, as the start asked before it was there.
        val via = if (globalStatus.value == Status.Started && !proxyMode) DefaultNetworkMonitor.defaultNetwork else null
        val resolved = com.vpn4tv.app.converter.HwidService.preResolveHosts(
            com.vpn4tv.app.Application.application, hosts, how = how, via = via,
        )
        if (resolved.isEmpty()) {
            Log.w(TAG, "DNS: no outbound hostnames resolved via DoH chain, keeping config as-is")
            noteServerNames(root, how)
            return jsonText
        }

        dns.optJSONArray("servers")?.put(org.json.JSONObject().apply {
            put("type", "hosts")
            put("tag", "dns-hosts")
            put("predefined", org.json.JSONObject().apply {
                resolved.forEach { (host, ips) -> put(host, org.json.JSONArray(ips)) }
            })
        }) ?: return jsonText

        val hostsRule = org.json.JSONObject().apply {
            put("domain", org.json.JSONArray(resolved.keys.toList()))
            put("server", "dns-hosts")
        }
        // org.json has no insert-at-index — rebuild with the hosts rule first.
        val oldRules = dns.optJSONArray("rules") ?: org.json.JSONArray()
        val newRules = org.json.JSONArray().put(hostsRule)
        for (i in 0 until oldRules.length()) newRules.put(oldRules.get(i))
        dns.put("rules", newRules)

        // The DNS rule above only answers queries; an outbound dials its server
        // through its own domain_resolver, else route.default_domain_resolver
        // (dns-direct), and never asks dns.rules. So the pins reach the proxies
        // only named on them: without this a blocked dns-direct left every
        // server addressed by name unreachable, pins or not.
        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.getJSONObject(i)
            if (outbound.optString("server", "") in resolved && !outbound.has("domain_resolver")) {
                outbound.put("domain_resolver", "dns-hosts")
            }
        }

        Log.i(TAG, "DNS: pinned ${resolved.size}/${hosts.distinct().size} outbound hostnames via DoH chain")
        noteServerNames(root, how)
        return root.toString()
    }
}
