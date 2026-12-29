package com.vpn4tv.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.vpn4tv.app.R
import com.vpn4tv.app.billing.PlayBilling
import kotlinx.coroutines.launch
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import androidx.tv.material3.Text as TvText

/**
 * The key bought in Google Play, on the add-key screen where the Play account's country buys there (outside Russia
 * and India): a button per term with its price in the buyer's currency, the trial when Play offers it, and the
 * terms of renewal. The purchase goes through Play's own sheet; the key comes from the head and is added like one
 * from the bot ([onKeyAdded]). Play policy: the price, the term, the trial and how to cancel are said before buying.
 */
@Composable
fun PlayPurchaseSection(onKeyAdded: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var plans by remember { mutableStateOf<List<PlayBilling.Plan>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var subscribed by remember { mutableStateOf(false) }
    val pendingText = stringResource(R.string.play_pending)
    val ownedText = stringResource(R.string.play_already_owned)

    LaunchedEffect(Unit) {
        PlayBilling.plans().fold({ plans = it }, { failure = it.message ?: it.javaClass.simpleName })
        subscribed = PlayBilling.activeToken() != null
        // A purchase made earlier on this Google account (another device, a reinstall) comes back by itself.
        PlayBilling.restore(force = true, announce = true)
    }
    LaunchedEffect(Unit) {
        PlayBilling.events.collect { event ->
            busy = false
            when (event) {
                is PlayBilling.Event.KeyAdded -> onKeyAdded()
                PlayBilling.Event.Pending -> message = pendingText
                PlayBilling.Event.Cancelled -> message = null
                PlayBilling.Event.AlreadyOwned -> message = ownedText
                is PlayBilling.Event.Failed -> message = event.why
            }
        }
    }

    val colors = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Label(stringResource(R.string.play_buy_title), title = true)
        // A subscription in force: a term chosen here replaces it (PlayBilling.buy), said before Play's sheet opens.
        if (subscribed) Label(stringResource(R.string.play_change_plan_hint), muted = true)
        val list = plans
        when {
            failure != null -> Label(stringResource(R.string.play_unavailable, failure.orEmpty()), muted = true)
            list == null -> CircularProgressIndicator(Modifier.size(28.dp))
            list.isEmpty() -> Label(stringResource(R.string.play_unavailable, "—"), muted = true)
            else -> {
                list.forEach { plan ->
                    val term = stringResource(termOf(plan.basePlanId))
                    val devices = pluralStringResource(R.plurals.play_devices, plan.devices, plan.devices)
                    val first = "$term · ${plan.price}"
                    val second = if (plan.trialDays > 0) {
                        pluralStringResource(R.plurals.play_trial_then, plan.trialDays, plan.trialDays) + " · " + devices
                    } else devices
                    val buy = {
                        val activity = context.findActivity()
                        if (activity != null && !busy) {
                            busy = true
                            message = null
                            scope.launch { if (!PlayBilling.buy(activity, plan)) busy = false }
                        }
                    }
                    if (Device.isTv) {
                        TvOutlinedButton(onClick = buy, modifier = Modifier.fillMaxWidth(), focusedScale = 1.03f, fillWidth = true) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                TvText(first, style = TvMaterialTheme.typography.titleMedium)
                                TvText(second, style = TvMaterialTheme.typography.bodySmall)
                            }
                        }
                    } else {
                        OutlinedButton(onClick = buy, modifier = Modifier.fillMaxWidth(), enabled = !busy) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(vertical = 4.dp)) {
                                Text(first, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text(second, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            }
                        }
                    }
                }
                // A word about the trial only where Play gives one: not in every country (from 2026-12-29 none in
                // eleven Arab ones), and not to an account that has had it.
                val trial = list.any { it.trialDays > 0 }
                Label(stringResource(if (trial) R.string.play_renews_trial else R.string.play_renews), muted = true)
            }
        }
        message?.let {
            Spacer(Modifier.height(4.dp))
            Label(it, muted = false, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

@Composable
private fun Label(text: String, title: Boolean = false, muted: Boolean = false, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val color = if (muted) colors.onSurfaceVariant else colors.onBackground
    if (Device.isTv) {
        val type = TvMaterialTheme.typography
        TvText(text, style = if (title) type.titleMedium else type.bodyMedium, color = color, textAlign = TextAlign.Center, modifier = modifier)
    } else {
        val type = MaterialTheme.typography
        Text(text, style = if (title) type.titleMedium else type.bodyMedium, color = color, textAlign = TextAlign.Center, modifier = modifier)
    }
}

/**
 * Whether this device's Play account buys the key in Play (outside Russia and India): the country kept from the
 * last time at once, then Play's answer. Where it does, nothing in the app says «add a key through Telegram»
 * (owner, 2026-12-03: «у тебя ложное "Добавить ключ через Телеграм" на неру-аккаунтах»).
 */
@Composable
fun rememberBuysInPlay(): Boolean {
    val country by androidx.compose.runtime.produceState(PlayBilling.knownCountry()) { value = PlayBilling.country() }
    return PlayBilling.buysInPlay(country)
}

/** On Home: Google's message about a payment that did not go through, if there is one ([PlayBilling.showPaymentMessage]). */
@Composable
fun PaymentMessageOnOpen() {
    val context = LocalContext.current
    val home = LocalLifecycleOwner.current
    LaunchedEffect(home) {
        val activity = context.findActivity() ?: return@LaunchedEffect
        home.repeatOnLifecycle(Lifecycle.State.RESUMED) { PlayBilling.showPaymentMessage(activity) }
    }
}

private fun termOf(basePlanId: String): Int = when (basePlanId) {
    "p1w" -> R.string.play_term_week
    "p1m" -> R.string.play_term_month
    "p6m" -> R.string.play_term_half_year
    "p1y" -> R.string.play_term_year
    else -> R.string.play_term_other
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
