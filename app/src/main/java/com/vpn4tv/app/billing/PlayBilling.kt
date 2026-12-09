package com.vpn4tv.app.billing

import android.app.Activity
import android.util.Log
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.GetBillingConfigParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import com.vpn4tv.app.Application
import com.vpn4tv.app.database.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Google Play Billing: the key bought as a Play subscription (owner, 2026-12-03: «Чтобы вернуться в Гугл плей
 * других стран кроме рф и Индии нам нужно реализовать покупку ключа через встроенный биллинг Гугла»).
 *
 * Who buys here: the account's Play country (BillingConfig) outside Russia and India. Russia has no Play payments
 * and India was approved with Tribute («Индию одобрили с трибьютом, не трогаем»), so both keep the bot. A device
 * without Play (Fire TV, Huawei) or a Play that does not answer keeps the bot too.
 *
 * One subscription, [PRODUCT_ID], with a base plan per term (p1w, p1m, p6m, p1y) and a 3-day free trial offer that
 * Play shows only to whom it applies. The purchase goes to the head ([PlayKeys]), which checks it with Google,
 * issues or extends the key, acknowledges the purchase and answers with the key's link, which is added as a usual
 * key. The app never acknowledges: a purchase the head did not take is refunded by Google after 3 days.
 */
object PlayBilling {
    private const val TAG = "PlayBilling"
    const val PRODUCT_ID = "vpn4tv_premium"
    private val BOT_COUNTRIES = setOf("RU", "IN")
    private val PLAN_ORDER = listOf("p1w", "p1m", "p6m", "p1y")

    /** Whether this Play country buys the key in Play (empty: Play has not answered yet, the bot as before). */
    fun buysInPlay(country: String): Boolean = country.isNotEmpty() && country.uppercase() !in BOT_COUNTRIES

    /** The country Play gave last time ("" if never): known at once, before Play answers again. */
    fun knownCountry(): String = Settings.playCountry

    /** One term on sale: the base plan, the offer to buy it with (the trial one when Play offers it), the price. */
    data class Plan(
        val basePlanId: String,
        val offerToken: String,
        /** The price after the trial, as Play formats it in the buyer's currency. */
        val price: String,
        /** ISO 8601 period of the price, P1W / P1M / P6M / P1Y. */
        val period: String,
        /** Free days before the first payment, 0 without a trial. */
        val trialDays: Int,
        internal val details: ProductDetails,
    ) {
        /** Devices the key allows: as Tribute's, 6 for half a year and a year, 3 for a week and a month. */
        val devices: Int get() = if (basePlanId == "p6m" || basePlanId == "p1y") 6 else 3
    }

    /** What became of a purchase, for the screen that started it. */
    sealed interface Event {
        data class KeyAdded(val name: String) : Event
        data object Pending : Event
        data object Cancelled : Event
        /** The term chosen is the one this Google account already has. */
        data object AlreadyOwned : Event
        data class Failed(val why: String) : Event
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val eventFlow = MutableSharedFlow<Event>(extraBufferCapacity = 8)
    val events: SharedFlow<Event> = eventFlow

    private val listener = PurchasesUpdatedListener { result, purchases ->
        when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> purchases.orEmpty().forEach { p -> scope.launch { take(p) } }
            BillingClient.BillingResponseCode.USER_CANCELED -> eventFlow.tryEmit(Event.Cancelled)
            // Already bought on this Google account: the key comes back like a restore.
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                eventFlow.tryEmit(Event.AlreadyOwned)
                scope.launch { restore(force = true, announce = true) }
            }
            else -> eventFlow.tryEmit(Event.Failed(describe(result)))
        }
    }

    private val client: BillingClient by lazy {
        BillingClient.newBuilder(Application.application)
            .setListener(listener)
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .enableAutoServiceReconnection()
            .build()
    }
    private val connecting = Mutex()

    private suspend fun ready(): Boolean = connecting.withLock {
        if (client.isReady) return@withLock true
        withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine { c ->
                client.startConnection(object : BillingClientStateListener {
                    override fun onBillingSetupFinished(result: BillingResult) {
                        if (c.isActive) c.resume(result.responseCode == BillingClient.BillingResponseCode.OK)
                        if (result.responseCode != BillingClient.BillingResponseCode.OK) Log.w(TAG, "setup: ${describe(result)}")
                    }

                    override fun onBillingServiceDisconnected() {
                        if (c.isActive) c.resume(false)
                    }
                })
            }
        } ?: false
    }

    /**
     * The account's Play country, asked anew (kept in [Settings.playCountry]); the one kept before when Play does
     * not answer, "" when it never did.
     */
    suspend fun country(): String {
        val code = runCatching {
            if (!ready()) return@runCatching null
            withTimeoutOrNull(15_000) {
                suspendCancellableCoroutine<String?> { c ->
                    client.getBillingConfigAsync(GetBillingConfigParams.newBuilder().build()) { result, config ->
                        if (c.isActive) c.resume(if (result.responseCode == BillingClient.BillingResponseCode.OK) config?.countryCode else null)
                    }
                }
            }
        }.getOrNull()
        if (!code.isNullOrBlank() && code != Settings.playCountry) Settings.playCountry = code.uppercase()
        return Settings.playCountry
    }

    /** The terms on sale in the buyer's currency, week to year; a failure says why in words. */
    suspend fun plans(): Result<List<Plan>> = runCatching {
        check(ready()) { "Google Play is not available" }
        val params = QueryProductDetailsParams.newBuilder().setProductList(
            listOf(
                QueryProductDetailsParams.Product.newBuilder()
                    .setProductId(PRODUCT_ID).setProductType(BillingClient.ProductType.SUBS).build(),
            ),
        ).build()
        val result = client.queryProductDetails(params)
        check(result.billingResult.responseCode == BillingClient.BillingResponseCode.OK) { describe(result.billingResult) }
        val details = result.productDetailsList.orEmpty().firstOrNull { it.productId == PRODUCT_ID }
            ?: error("the subscription is not on sale in this country")
        plansOf(details)
    }

    private fun plansOf(details: ProductDetails): List<Plan> {
        val offers = details.subscriptionOfferDetails.orEmpty()
        return offers.groupBy { it.basePlanId }.mapNotNull { (basePlanId, group) ->
            val base = group.firstOrNull { it.offerId == null } ?: return@mapNotNull null
            // Play lists an offer only to whom it applies: a trial offer here is one this account may take.
            val trial = group.firstOrNull { o ->
                o.offerId != null && o.pricingPhases.pricingPhaseList.firstOrNull()?.priceAmountMicros == 0L
            }
            val chosen = trial ?: base
            val recurring = chosen.pricingPhases.pricingPhaseList.last()
            val free = trial?.pricingPhases?.pricingPhaseList?.firstOrNull()?.billingPeriod
            Plan(basePlanId, chosen.offerToken, recurring.formattedPrice, recurring.billingPeriod, free?.let(::days) ?: 0, details)
        }.sortedBy { PLAN_ORDER.indexOf(it.basePlanId).let { i -> if (i < 0) Int.MAX_VALUE else i } }
    }

    /** Days in an ISO 8601 period such as P3D or P1W. */
    internal fun days(period: String): Int {
        val m = Regex("""P(?:(\d+)W)?(?:(\d+)D)?""").matchEntire(period) ?: return 0
        return (m.groupValues[1].toIntOrNull() ?: 0) * 7 + (m.groupValues[2].toIntOrNull() ?: 0)
    }

    /** Opens Play's purchase sheet; the outcome comes as an [Event]. */
    suspend fun buy(activity: Activity, plan: Plan): Boolean {
        if (!ready()) {
            eventFlow.tryEmit(Event.Failed("Google Play is not available"))
            return false
        }
        val builder = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(
                listOf(
                    BillingFlowParams.ProductDetailsParams.newBuilder()
                        .setProductDetails(plan.details).setOfferToken(plan.offerToken).build(),
                ),
            )
            .setObfuscatedAccountId(accountId())
        // A subscription this Google account already has is replaced, not bought a second time: without the old
        // purchase Play answers «No podemos cambiar tu plan de suscripción» (owner's Pixel 10, 2026-12-04, choosing
        // another term over his weekly test subscription). The new term is paid at once and the time left of the
        // old one is carried over to it; the head keeps the same key for the purchase that replaces
        // (linkedPurchaseToken). Our terms are base plans of ONE subscription, and there Play takes only
        // CHARGE_FULL_PRICE or WITHOUT_PRORATION: WITH_TIME_PRORATION (58002–58006) failed with «Se produjo un error»
        // (owner's Mi Stick, 2026-12-09); the owner chose paying at once.
        activeToken()?.let { old ->
            builder.setSubscriptionUpdateParams(
                BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                    .setOldPurchaseToken(old)
                    .setSubscriptionReplacementMode(
                        BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_FULL_PRICE,
                    )
                    .build(),
            )
        }
        val result = client.launchBillingFlow(activity, builder.build())
        if (result.responseCode != BillingClient.BillingResponseCode.OK) {
            eventFlow.tryEmit(Event.Failed(describe(result)))
            return false
        }
        return true
    }

    /** The purchase token of this account's subscription that is in force, or null. */
    suspend fun activeToken(): String? {
        if (!ready()) return null
        val result = client.queryPurchasesAsync(
            QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build(),
        )
        if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) return null
        return result.purchasesList.firstOrNull { p ->
            PRODUCT_ID in p.products && p.purchaseState == Purchase.PurchaseState.PURCHASED
        }?.purchaseToken
    }

    /** A purchase Play reported: to the head, then its key into the app (on the IO scope it is launched in). */
    private suspend fun take(purchase: Purchase) {
        val productId = purchase.products.firstOrNull() ?: PRODUCT_ID
        when (val outcome = PlayKeys.redeem(purchase.purchaseToken, productId)) {
            is PlayKeys.Outcome.Key -> {
                val added = PlayKeys.addKey(Application.application, outcome)
                eventFlow.tryEmit(added.fold({ Event.KeyAdded(it) }, { Event.Failed(it.message ?: "the key was not added") }))
            }
            PlayKeys.Outcome.Pending -> {
                eventFlow.tryEmit(Event.Pending)
                PlayKeys.retryLater(purchase.purchaseToken, productId)
            }
            is PlayKeys.Outcome.Gone -> eventFlow.tryEmit(Event.Failed(outcome.reason))
            is PlayKeys.Outcome.Refused -> eventFlow.tryEmit(Event.Failed(outcome.reason))
            is PlayKeys.Outcome.RetryLater -> {
                eventFlow.tryEmit(Event.Failed(outcome.why))
                PlayKeys.retryLater(purchase.purchaseToken, productId)
            }
        }
    }

    private val restoring = Mutex()

    /**
     * The Play subscriptions of this Google account to the head again (at launch, at most every 6 hours unless
     * [force]): a new device or a reinstall gets its key back, a renewed one its new term. The key of the latest
     * term is added if the app does not have it.
     */
    suspend fun restore(force: Boolean = false, announce: Boolean = false) = withContext(Dispatchers.IO) { restoreOnIo(force, announce) }

    private suspend fun restoreOnIo(force: Boolean, announce: Boolean) = restoring.withLock {
        if (!buysInPlay(country())) return@withLock
        val now = System.currentTimeMillis()
        if (!force && now - Settings.playRestoredAt < 6 * 3600_000L) return@withLock
        if (!ready()) return@withLock
        val result = client.queryPurchasesAsync(
            QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build(),
        )
        if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) return@withLock
        Settings.playRestoredAt = now
        val keys = result.purchasesList.mapNotNull { p ->
            PlayKeys.redeem(p.purchaseToken, p.products.firstOrNull() ?: PRODUCT_ID) as? PlayKeys.Outcome.Key
        }
        val latest = keys.maxByOrNull { it.expiresAt.orEmpty() } ?: return@withLock
        // Announced only when the key was not in the app yet: the add-key screen closes on KeyAdded, and with the
        // subscription's key already there it closed at once, leaving no way to change the term (owner,
        // 2026-12-04: «при нажатии "купить или добавить" он уходит сразу в добавление»).
        val known = PlayKeys.hasKey(latest.url)
        val added = PlayKeys.addKey(Application.application, latest)
        if (announce && !known) eventFlow.tryEmit(added.fold({ Event.KeyAdded(it) }, { Event.Failed(it.message ?: "") }))
    }

    /** Random per installation: Play's obfuscatedAccountId, which the head keeps beside the purchase. */
    fun accountId(): String {
        val kept = Settings.playAccountId
        if (kept.isNotEmpty()) return kept
        return UUID.randomUUID().toString().also { Settings.playAccountId = it }
    }

    private fun describe(result: BillingResult): String =
        "Google Play: ${result.responseCode}" + result.debugMessage.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
}
