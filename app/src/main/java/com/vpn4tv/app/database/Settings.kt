package com.vpn4tv.app.database

import androidx.room.Room
import com.vpn4tv.app.Application

import com.vpn4tv.app.bg.ProxyService
import com.vpn4tv.app.bg.VPNService
import com.vpn4tv.app.constant.Path
import com.vpn4tv.app.constant.ServiceMode
import com.vpn4tv.app.constant.SettingsKey
import com.vpn4tv.app.database.preference.KeyValueDatabase
import com.vpn4tv.app.database.preference.RoomPreferenceDataStore
import com.vpn4tv.app.ktx.boolean
import com.vpn4tv.app.ktx.int
import com.vpn4tv.app.ktx.long
import com.vpn4tv.app.ktx.string
import com.vpn4tv.app.ktx.stringSet
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch

object Settings {
    @OptIn(DelicateCoroutinesApi::class)
    private val instance by lazy {
        Application.application.getDatabasePath(Path.SETTINGS_DATABASE_PATH).parentFile?.mkdirs()
        Room.databaseBuilder(
            Application.application,
            KeyValueDatabase::class.java,
            Path.SETTINGS_DATABASE_PATH,
        ).allowMainThreadQueries()
            .fallbackToDestructiveMigration()
            .setQueryExecutor { GlobalScope.launch { it.run() } }
            .build()
    }
    val dataStore = RoomPreferenceDataStore(instance.keyValuePairDao())
    var selectedProfile by dataStore.long(SettingsKey.SELECTED_PROFILE) { -1L }

    /**
     * Base port for the local xray bridge (and, offset, the other bridges). Randomized once on first
     * launch and persisted so scanners cannot rely on a fixed well-known port.
     * Range: 20000–59000 (high unprivileged, avoids common services).
     *
     * WARNING: the underlying PreferenceProxy re-evaluates the default lambda
     * on every read when the key is missing from the DB, which would produce
     * a *different* port each time. Use [ensureXrayPortBase] early in app
     * startup to persist a stable value before anyone reads it.
     */
    var xrayPortBase by dataStore.int(SettingsKey.XRAY_PORT_BASE) { 0 }

    /** Persist a stable xrayPortBase on first launch. Safe to call repeatedly. */
    fun ensureXrayPortBase() {
        if (xrayPortBase == 0) {
            xrayPortBase = (20000..59000).random()
        }
    }
    /**
     * Active runtime mode. Persisted directly from the Settings UI — the user
     * toggles "VPN" (default, full TUN) vs "Proxy" (sing-box as a local
     * SOCKS5 listener on 127.0.0.1:12334, no VPN permission needed). Legacy
     * sing-box-for-android auto-derived this from the profile content; we
     * let the user decide because the Proxy mode is specifically for devices
     * where the VPN consent dialog was stripped by the vendor.
     */
    var serviceMode by dataStore.string(SettingsKey.SERVICE_MODE) { ServiceMode.VPN }

    val isProxyMode: Boolean get() = serviceMode == ServiceMode.PROXY
    var startedByUser by dataStore.boolean(SettingsKey.STARTED_BY_USER)

    /**
     * What the saved configs were brought up to, versionCode * 100 + the
     * upgrade's shape (SavedConfigUpgrade runs at the first launch of any
     * other). 0: never, e.g. 5.3.x and older.
     */
    var configUpgradeVersion by dataStore.int(SettingsKey.CONFIG_UPGRADE_VERSION) { 0 }
    var autoConnectOnBoot by dataStore.boolean(SettingsKey.AUTO_CONNECT_ON_BOOT) { true }

    // FakeDNS (sing-box fakeip): apps get instant fake IPs from
    // 198.18.0.0/15, the sniffed domain travels to the proxy server which
    // resolves it remotely — the ISP never sees a plaintext DNS query, so
    // DNS-level blocking can't poison resolution. Disabled automatically
    // for outline/wireproxy-only profiles in ConfigGenerator (their UDP
    // path routes direct and fake IPs would leak unroutable).
    //
    // DEFAULT ON again as of 5.1.9 (key fake_dns_v3 re-defaults every install).
    // FakeDNS resolves the sniffed domain REMOTELY through the proxy, so the
    // ISP/TSPU never sees the DNS query — the strongest bypass for the 2026-07
    // RKN DNS purge, complementing the direct-resolver fallback chain.
    // 5.1.2 flipped this OFF because default-on FakeDNS was CORRELATED with a
    // connect hang before Status.Started (the fakeip graph / cache_file
    // bootstrap). That hang was later addressed by the 5.1.5 awaitLibboxReady
    // latch + 5.1.6 systemCertificates fix; and fakeDnsAutoDisabled (the
    // post-connect health check) turns FakeDNS off on nets where the fakeip
    // path is broken. Residual risk: a hang strictly BEFORE Status.Started
    // still can't be auto-caught — acceptable given the bypass value.
    var fakeDns by dataStore.boolean(SettingsKey.FAKE_DNS) { true }

    private val UKRAINIAN_TIME_ZONES = setOf("Europe/Kyiv", "Europe/Kiev", "Europe/Uzhgorod", "Europe/Zaporozhye")

    /**
     * "Everything through VPN". Off by default: Russian sites and services go
     * direct ("Russia direct", BoxService/RussiaDirect), for everyone without
     * a question, updated installs included. On by default in Ukrainian time
     * zones, where Russian sites are blocked locally, until the user picks a
     * side: the default is read anew while the key has no entry. On by default too where the Play account's
     * country is known and is not Russia (owner, 2026-12-03, for buyers in Play outside Russia).
     */
    var allThroughVpn by dataStore.boolean(SettingsKey.ALL_THROUGH_VPN) {
        inUkrainianTimeZone() || playCountry.let { it.isNotEmpty() && it != "RU" }
    }

    /** The Play account's country (BillingConfig), "" until Play answered: RU and IN keep the bot. */
    var playCountry by dataStore.string(SettingsKey.PLAY_COUNTRY) { "" }
    var playAccountId by dataStore.string(SettingsKey.PLAY_ACCOUNT_ID) { "" }
    /** JSON: key link → {orderId, state, expiresAt, productId, token}, as the head last answered. */
    var playPurchases by dataStore.string(SettingsKey.PLAY_PURCHASES) { "" }
    var playRestoredAt by dataStore.long(SettingsKey.PLAY_RESTORED_AT) { 0L }

    fun inUkrainianTimeZone(): Boolean = try {
        java.util.TimeZone.getDefault().id in UKRAINIAN_TIME_ZONES
    } catch (_: Exception) {
        false
    }

    /** "Current server in the notification" (phones; it used to mean the speed). */
    var dynamicNotification by dataStore.boolean(SettingsKey.DYNAMIC_NOTIFICATION) { true }

    /** The question before the notification permission was shown once, after a connect: never again. */
    var notificationPromptShown by dataStore.boolean(SettingsKey.NOTIFICATION_PROMPT_SHOWN) { false }

    /**
     * The system's permission dialog was asked for at least once. Asked
     * before and no rationale due: Android shows it no more, the button
     * leads to the app's notification settings instead.
     */
    var notificationPermissionRequested by dataStore.boolean(SettingsKey.NOTIFICATION_PERMISSION_REQUESTED) { false }

    /**
     * The VPN permission as last seen: VpnService.prepare gave no intent, or a
     * tun came up; cleared when the system takes the VPN away. Only a hint
     * for what is drawn without a tap (the widget): prepare() itself makes
     * this app the VPN app and so ends another app's running VPN.
     *
     * Kept in memory and written to the database on a thread of its own: it
     * is set on the main thread at a tap on Connect, at the consent window's
     * answer and when Android takes the VPN away, and a write to the settings
     * database took over five seconds on a Xiaomi MiTV (Google Play, 5.6.0:
     * ANR 0862bc8555 in Settings.setVpnPermissionSeen from MainActivity.doConnect,
     * and in the same hour a RemoteServiceException on that model, the
     * service's start held up behind it). The app has one process, so the
     * value in memory is the only one.
     */
    var vpnPermissionSeen: Boolean
        get() {
            synchronized(vpnPermissionLock) { vpnPermissionCache }?.let { return it }
            // The first read in a process: from the database and outside the lock, so that a
            // setter on the main thread never waits for a disk. A value set meanwhile wins.
            val stored = dataStore.getBoolean(SettingsKey.VPN_PERMISSION_SEEN, false)
            return synchronized(vpnPermissionLock) {
                vpnPermissionCache ?: stored.also { vpnPermissionCache = it }
            }
        }
        set(value) = synchronized(vpnPermissionLock) {
            if (vpnPermissionCache == value) return
            vpnPermissionCache = value
            // One thread, in the order set: the last value is the one written.
            settingsWriter.execute {
                runCatching { dataStore.putBoolean(SettingsKey.VPN_PERMISSION_SEEN, value) }
            }
        }
    private val vpnPermissionLock = Any()
    private var vpnPermissionCache: Boolean? = null
    private val settingsWriter = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "settings-writer").apply { isDaemon = true }
    }
    var disableDeprecatedWarnings by dataStore.boolean(SettingsKey.DISABLE_DEPRECATED_WARNINGS) { false }

    // Days of use (UsageMilestones): local calendar days since 1970, -1 none yet.
    var usageConnectDays by dataStore.int(SettingsKey.USAGE_CONNECT_DAYS) { 0 }
    var usageLastConnectDay by dataStore.long(SettingsKey.USAGE_LAST_CONNECT_DAY) { -1L }
    var usageCleanDays by dataStore.int(SettingsKey.USAGE_CLEAN_DAYS) { 0 }
    var usageLastCleanDay by dataStore.long(SettingsKey.USAGE_LAST_CLEAN_DAY) { -1L }

    /** When Google Play's rating card was last asked for (ms), 0 never; "Rate" in the app counts too. */
    var reviewAskedAt by dataStore.long(SettingsKey.REVIEW_ASKED_AT) { 0L }

    /** When the app's own request for a rating was shown, or "Rate" in Settings pressed (ms), 0 never: it shows once. */
    var ratePanelAt by dataStore.long(SettingsKey.RATE_PANEL_AT) { 0L }

    /** "Don't ask again" on that request: neither it nor Google Play's card is asked for again. */
    var rateNever by dataStore.boolean(SettingsKey.RATE_NEVER) { false }

    /** Android 13+ asked once whether to add the Quick Settings tile. */
    var tileOffered by dataStore.boolean(SettingsKey.TILE_OFFERED) { false }

    /** The tile is in the user's Quick Settings (its service's added/removed calls). */
    var tileAdded by dataStore.boolean(SettingsKey.TILE_ADDED) { false }

    /** The home-screen widget was offered once. */
    var widgetOffered by dataStore.boolean(SettingsKey.WIDGET_OFFERED) { false }

    var quickActionToken by dataStore.string(SettingsKey.QUICK_ACTION_TOKEN) { "" }

    const val PER_APP_PROXY_DISABLED = 0
    const val PER_APP_PROXY_EXCLUDE = 1
    const val PER_APP_PROXY_INCLUDE = 2

    var autoRedirect by dataStore.boolean(SettingsKey.AUTO_REDIRECT) { false }
    var perAppProxyEnabled by dataStore.boolean(SettingsKey.PER_APP_PROXY_ENABLED) { false }
    var perAppProxyMode by dataStore.int(SettingsKey.PER_APP_PROXY_MODE) { PER_APP_PROXY_EXCLUDE }
    var perAppProxyList by dataStore.stringSet(SettingsKey.PER_APP_PROXY_LIST) { emptySet() }
    var perAppProxyManagedMode by dataStore.boolean(SettingsKey.PER_APP_PROXY_MANAGED_MODE) { false }
    var perAppProxyManagedList by dataStore.stringSet(SettingsKey.PER_APP_PROXY_MANAGED_LIST) { emptySet() }

    fun getEffectivePerAppProxyMode(): Int = if (perAppProxyManagedMode) {
        PER_APP_PROXY_EXCLUDE
    } else {
        perAppProxyMode
    }

    fun getEffectivePerAppProxyList(): Set<String> = if (perAppProxyManagedMode) {
        perAppProxyManagedList
    } else {
        perAppProxyList
    }

    /** The list shapes the tunnel: on, and not «only the chosen» with nothing chosen (bg/PerAppMode). */
    fun perAppProxyActive(): Boolean = com.vpn4tv.app.bg.PerAppMode.runs(
        enabled = perAppProxyEnabled,
        onlyChosen = getEffectivePerAppProxyMode() == PER_APP_PROXY_INCLUDE,
        chosen = getEffectivePerAppProxyList().count { it != com.vpn4tv.app.Application.application.packageName },
    )

    var allowBypass by dataStore.boolean(SettingsKey.ALLOW_BYPASS) { false }

    /**
     * Default-on LAN bypass: traffic to RFC1918 / link-local / ULA / multicast
     * stays on the underlying network instead of going through the VPN tunnel.
     * Enables Chromecast, Plex/Jellyfin on local NAS, router admin panels, etc.
     * The ip_is_private rule is injected at service start in [BoxService] so
     * a toggle in Settings takes effect on the next reconnect without a
     * subscription refetch. Irrelevant to proxy mode (sing-box only sees
     * traffic apps explicitly route through SOCKS5, LAN traffic never lands
     * there in the first place).
     */
    var bypassLan by dataStore.boolean(SettingsKey.BYPASS_LAN) { true }

    var systemProxyEnabled by dataStore.boolean(SettingsKey.SYSTEM_PROXY_ENABLED) { true }

    var privilegeSettingsEnabled by dataStore.boolean(SettingsKey.PRIVILEGE_SETTINGS_ENABLED) { false }
    var privilegeSettingsList by dataStore.stringSet(SettingsKey.PRIVILEGE_SETTINGS_LIST) { emptySet() }
    var privilegeSettingsInterfaceRenameEnabled by dataStore.boolean(
        SettingsKey.PRIVILEGE_SETTINGS_INTERFACE_RENAME_ENABLED,
    ) { false }
    var privilegeSettingsInterfacePrefix by dataStore.string(SettingsKey.PRIVILEGE_SETTINGS_INTERFACE_PREFIX) { "wlan" }

    var oomKillerEnabled by dataStore.boolean(SettingsKey.OOM_KILLER_ENABLED) { false }
    var oomKillerDisabled by dataStore.boolean(SettingsKey.OOM_KILLER_DISABLED) { true }
    var oomMemoryLimitMB by dataStore.int(SettingsKey.OOM_MEMORY_LIMIT_MB) { 50 }

    /**
     * Restart the VPN after Android ends the app while it runs (bg/RestartService, bg/StickyRestart). Off by default;
     * offered after such an end (ui/VpnEndedOffer), and switched off by three restarts within an hour.
     */
    var restartAfterKill by dataStore.boolean(SettingsKey.RESTART_AFTER_KILL) { false }

    /** When the app last offered the restart after a kill or explained TCL's guard (ui/VpnEndedOffer); 0: never. */
    var vpnEndedOfferedAt by dataStore.long(SettingsKey.VPN_ENDED_OFFERED_AT) { 0L }

    var dashboardItemOrder by dataStore.string(SettingsKey.DASHBOARD_ITEM_ORDER) { "" }
    var dashboardDisabledItems by dataStore.stringSet(SettingsKey.DASHBOARD_DISABLED_ITEMS) { emptySet() }

    fun serviceClass(): Class<*> = when (serviceMode) {
        ServiceMode.PROXY -> ProxyService::class.java
        else -> VPNService::class.java
    }
}
