package com.vpn4tv.app.constant

object SettingsKey {
    const val SELECTED_PROFILE = "selected_profile"
    const val XRAY_PORT_BASE = "xray_port_base"
    const val SERVICE_MODE = "service_mode"
    const val DYNAMIC_NOTIFICATION = "dynamic_notification"
    // Android 13+: the app's own question before the system's (once), and
    // whether the system's has been asked at least once.
    const val NOTIFICATION_PROMPT_SHOWN = "notification_prompt_shown"
    const val NOTIFICATION_PERMISSION_REQUESTED = "notification_permission_requested"
    // The VPN permission as last seen (prepare gave no intent, a tun came up),
    // for what is drawn without asking Android: the widget.
    const val VPN_PERMISSION_SEEN = "vpn_permission_seen"
    const val DISABLE_DEPRECATED_WARNINGS = "disable_deprecated_warnings"

    // Days of use (UsageMilestones) and what waits for them: the offers of
    // the Quick Settings tile and the widget (once each), the Play rating.
    const val USAGE_CONNECT_DAYS = "usage_connect_days"
    const val USAGE_LAST_CONNECT_DAY = "usage_last_connect_day"
    const val USAGE_CLEAN_DAYS = "usage_clean_days"
    const val USAGE_LAST_CLEAN_DAY = "usage_last_clean_day"
    const val REVIEW_ASKED_AT = "review_asked_at"
    const val RATE_PANEL_AT = "rate_panel_at"
    const val RATE_NEVER = "rate_never"
    const val TILE_OFFERED = "tile_offered"
    const val TILE_ADDED = "tile_added"
    const val WIDGET_OFFERED = "widget_offered"

    // Proves that a connect or disconnect intent came from the app's own
    // shortcut or tile: MainActivity is exported, its actions must not be.
    const val QUICK_ACTION_TOKEN = "quick_action_token"

    const val AUTO_REDIRECT = "auto_redirect"
    const val PER_APP_PROXY_ENABLED = "per_app_proxy_enabled"
    const val PER_APP_PROXY_MODE = "per_app_proxy_mode"
    const val PER_APP_PROXY_LIST = "per_app_proxy_list"
    const val PER_APP_PROXY_MANAGED_MODE = "per_app_proxy_managed_mode"
    const val PER_APP_PROXY_MANAGED_LIST = "per_app_proxy_managed_list"
    const val PER_APP_PROXY_PACKAGE_QUERY_MODE = "per_app_proxy_package_query_mode"

    const val AUTO_CONNECT_ON_BOOT = "auto_connect_on_boot"
    const val ALLOW_BYPASS = "allow_bypass"
    const val BYPASS_LAN = "bypass_lan"
    const val SYSTEM_PROXY_ENABLED = "system_proxy_enabled"
    // Key-versioned so a default flip re-defaults EVERY install (renaming
    // orphans the old persisted value → the new default applies to all):
    //  - "fake_dns"    5.1.0/5.1.1: default ON, but hung connect on some nets.
    //  - "fake_dns_v2" 5.1.3: default OFF, to escape the persisted-true hangs.
    //  - "fake_dns_v3" 5.1.9: default ON again. FakeDNS resolves the sniffed
    //    domain REMOTELY through the tunnel, so the ISP never sees the query —
    //    the strongest bypass for the 2026-07 RKN DNS purge. Safe now because
    //    fakeDnsAutoDisabled (post-connect health check) turns it off on nets
    //    where the fakeip path is broken — the protection 5.1.2 lacked.
    const val FAKE_DNS = "fake_dns_v3"
    // "Everything through VPN" (5.4.0), the off switch of "Russia direct".
    // No entry means the default (off: Russia direct on), for updated
    // installs too. To re-default everyone later, rename the key as above.
    const val ALL_THROUGH_VPN = "all_through_vpn"

    // Google Play Billing (5.8.0): the account's Play country, the per-install obfuscatedAccountId, what the head
    // said about this device's Play purchases (by key link) and when they were last sent to it.
    const val PLAY_COUNTRY = "play_country"
    const val PLAY_ACCOUNT_ID = "play_account_id"
    const val PLAY_PURCHASES = "play_purchases"
    const val PLAY_RESTORED_AT = "play_restored_at"

    const val PRIVILEGE_SETTINGS_ENABLED = "hide_settings_enabled"
    const val PRIVILEGE_SETTINGS_LIST = "hide_settings_list"
    const val PRIVILEGE_SETTINGS_INTERFACE_RENAME_ENABLED = "hide_settings_interface_rename_enabled"
    const val PRIVILEGE_SETTINGS_INTERFACE_PREFIX = "hide_settings_interface_prefix"

    // OOM killer
    const val OOM_KILLER_ENABLED = "oom_killer_enabled"
    const val OOM_KILLER_DISABLED = "oom_killer_disabled"
    const val OOM_MEMORY_LIMIT_MB = "oom_memory_limit_mb"

    // Restart of the VPN after Android ends the app (StickyRestart), and when the offer was last made (VpnEndedOffer).
    const val RESTART_AFTER_KILL = "restart_after_kill"
    const val VPN_ENDED_OFFERED_AT = "vpn_ended_offered_at"

    // dashboard
    const val DASHBOARD_ITEM_ORDER = "dashboard_item_order"
    const val DASHBOARD_DISABLED_ITEMS = "dashboard_disabled_items"

    // cache
    const val STARTED_BY_USER = "started_by_user"

    // The version code and upgrade shape the saved configs were last upgraded for (SavedConfigUpgrade).
    const val CONFIG_UPGRADE_VERSION = "config_upgrade_version"
}
