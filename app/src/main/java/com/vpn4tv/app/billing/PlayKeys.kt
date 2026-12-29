package com.vpn4tv.app.billing

import android.content.Context
import android.util.Log
import com.vpn4tv.app.Application
import com.vpn4tv.app.converter.HwidService
import com.vpn4tv.app.converter.Mirrors
import com.vpn4tv.app.converter.SubscriptionUpdater
import com.vpn4tv.app.database.ProfileManager
import com.vpn4tv.app.database.Settings
import com.vpn4tv.app.lan.ProfileImporter
import com.vpn4tv.app.ui.MainActivity
import com.vpn4tv.app.utils.LogPrivacy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The head's side of a Play purchase (contract agreed with the head, 2026-12-03): POST /play/purchase on
 * api.vpn4tv.com, then on the bell.a4e.ar mirror and those of the signed list (Mirrors), body {packageName, productId, purchaseToken, obfuscatedAccountId}.
 *   200 {key, expiresAt, state: active | grace | canceled, orderId} — the key's link, a usual /configs/… one;
 *   202 {state: pending} — the payment is still being processed;
 *   410 {reason: expired | revoked | on_hold | paused, expiresAt} — no right to the key now;
 *   400 {reason}; 429 and 503 — later.
 * The same purchase (and one that replaced it: a change of term, a resubscription) always gets the same key.
 */
object PlayKeys {
    private const val TAG = "PlayKeys"
    private const val URL = "https://api.vpn4tv.com/play/purchase"

    sealed interface Outcome {
        data class Key(val url: String, val expiresAt: String?, val state: String, val orderId: String?) : Outcome
        data object Pending : Outcome
        data class Gone(val reason: String, val expiresAt: String?) : Outcome
        data class Refused(val reason: String) : Outcome
        data class RetryLater(val why: String) : Outcome
    }

    suspend fun redeem(token: String, productId: String): Outcome = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("packageName", Application.application.packageName)
            .put("productId", productId)
            .put("purchaseToken", token)
            .put("obfuscatedAccountId", PlayBilling.accountId())
            .toString().toByteArray()
        var last = "no answer"
        // Reached and told to come later: the way is open, more doors would say the same.
        var reached = false
        for (url in HwidService.waysTo(URL, more = { !reached })) {
            try {
                val conn = HwidService.connected(url, pastVpn = false) {
                    it.requestMethod = "POST"
                    it.doOutput = true
                    it.connectTimeout = 20_000
                    it.readTimeout = 30_000
                    it.setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                val text = (if (code < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                conn.disconnect()
                val outcome = outcomeOf(code, text)
                if (outcome is Outcome.RetryLater) {
                    reached = true
                    last = outcome.why
                    continue
                }
                Mirrors.worked(url)
                if (outcome is Outcome.Key) remember(token, productId, outcome)
                return@withContext outcome
            } catch (e: Exception) {
                last = "${e.javaClass.simpleName}: ${e.message.orEmpty()}"
                Log.w(TAG, "purchase to $url: $last")
            }
        }
        Outcome.RetryLater(last)
    }

    internal fun outcomeOf(code: Int, text: String): Outcome {
        val json = runCatching { JSONObject(text) }.getOrNull()
        fun str(name: String): String? = json?.optString(name)?.takeIf { it.isNotEmpty() && it != "null" }
        return when (code) {
            200 -> str("key")?.let { Outcome.Key(it, str("expiresAt"), str("state") ?: "active", str("orderId")) }
                ?: Outcome.RetryLater("the answer has no key")
            202 -> Outcome.Pending
            410 -> Outcome.Gone(str("reason") ?: "expired", str("expiresAt"))
            400 -> Outcome.Refused(str("reason") ?: "bad request")
            else -> Outcome.RetryLater("HTTP $code" + (str("reason")?.let { ": $it" } ?: ""))
        }
    }

    /**
     * The key into the app, once: a key whose link the app already has is not added again (a restore at each
     * launch sends the same purchases). Returns the key's name.
     */
    suspend fun addKey(context: Context, key: Outcome.Key): Result<String> = withContext(Dispatchers.IO) {
        // Off the main thread whoever calls: the keys' database refuses the main thread (5.8.0 (58000) on a
        // Pixel 10, 2026-12-04: the add-key screen's restore ran this from its LaunchedEffect and the app fell).
        val existing = ProfileManager.list().firstOrNull { it.typed.remoteURL == key.url }
        if (existing != null) return@withContext Result.success(existing.name)
        ProfileImporter.importFromText(context, key.url)
    }

    /** The key with this link read anew from the server, into a running VPN too: after a late payment its term is new. */
    suspend fun refresh(context: Context, url: String): Unit = withContext(Dispatchers.IO) {
        val profile = ProfileManager.list().firstOrNull { it.typed.remoteURL == url } ?: return@withContext
        try {
            val outcome = SubscriptionUpdater.update(context, profile)
            // Home shows the term: it reads the key again.
            MainActivity.profileRefreshed.postValue((MainActivity.profileRefreshed.value ?: 0) + 1)
            SubscriptionUpdater.applyToRunningService(profile, outcome)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "the paid key was not refreshed: ${LogPrivacy.error(e)}")
        }
    }

    /** Whether the app already has the key with this link. */
    suspend fun hasKey(url: String): Boolean = withContext(Dispatchers.IO) {
        ProfileManager.list().any { it.typed.remoteURL == url }
    }

    /** A purchase not taken yet (pending payment, the head not reached): asked again after 30 s, 2 and 10 min. */
    fun retryLater(token: String, productId: String) {
        scope.launch {
            for (wait in listOf(30_000L, 120_000L, 600_000L)) {
                delay(wait)
                val outcome = redeem(token, productId)
                if (outcome is Outcome.Key) {
                    PlayKeys.addKey(Application.application, outcome)
                    return@launch
                }
                if (outcome is Outcome.Gone || outcome is Outcome.Refused) return@launch
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** What the head said about the purchases of this device, by key link: the order number for support. */
    data class Bought(val orderId: String?, val state: String, val expiresAt: String?, val productId: String)

    fun boughtFor(keyUrl: String): Bought? = runCatching {
        val all = JSONObject(Settings.playPurchases.ifEmpty { "{}" })
        all.optJSONObject(keyUrl)?.let {
            Bought(it.optString("orderId").ifEmpty { null }, it.optString("state"), it.optString("expiresAt").ifEmpty { null }, it.optString("productId"))
        }
    }.getOrNull()

    private fun remember(token: String, productId: String, key: Outcome.Key) {
        runCatching {
            val all = JSONObject(Settings.playPurchases.ifEmpty { "{}" })
            all.put(key.url, JSONObject().put("orderId", key.orderId ?: "").put("state", key.state)
                .put("expiresAt", key.expiresAt ?: "").put("productId", productId).put("token", token))
            Settings.playPurchases = all.toString()
        }
    }
}
