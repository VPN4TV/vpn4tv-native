package com.vpn4tv.app.bg

import org.json.JSONObject

/**
 * The root certificates the core checks servers against: a list of its own, Chrome's, and not Android's.
 *
 * Android's are read through Java, certificate by certificate, whenever a core is made: half a second on a Mi Box at
 * rest, up to two right after switching on, and 24 of 58 snapshots of starts that took too long stood in it
 * (December 2026); the core's own list takes a tenth of that. An old TV also lacks the roots of today. What is lost:
 * a root somebody has installed on the device by hand; the app's own requests still see it.
 */
internal object CoreRoots {
    /**
     * «chrome» and not «mozilla»: the core adds the anchors that our Chrome fingerprint announces to this list only
     * (common/tls/utls_chrome155_anchors.go).
     */
    private const val STORE = "chrome"

    /** [config] with the store named, unless it names one itself: a ready config of somebody's own knows better. */
    fun applyTo(config: String): String {
        val root = JSONObject(config)
        val own = root.optJSONObject("certificate")
        if (own?.optString("store")?.isNotEmpty() == true) return config
        root.put("certificate", (own ?: JSONObject()).put("store", STORE))
        return root.toString()
    }
}
