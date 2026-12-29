package com.vpn4tv.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import com.google.android.play.core.review.ReviewManagerFactory
import com.vpn4tv.app.bg.UsageMilestones
import com.vpn4tv.app.bg.UsageMilestones.Rating
import com.vpn4tv.app.database.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A rating in Google Play, asked for once the VPN has worked on five
 * different days without a failed start in between (UsageMilestones), in two
 * ways that never come together:
 *
 * Google Play's own card over the app (In-App Review), not again for half a
 * year. Google's rules for it: no question before it ("do you like the
 * app?"), no button for it, no reward, the card as Play draws it; Play also
 * limits how often it shows and never says whether it did. Without Google
 * Play, or with an install Play does not know, the request fails and nothing
 * shows.
 *
 * The app's own request, once: "Rate" opens the app's page in Google Play on
 * the same device, where a rating counts for that kind of device (a TV's
 * Google Play shows the ratings given on TVs), "Not now" closes it, "Don't
 * ask again" ends both ways for good. Only for an install from Google Play
 * whose Play Store opens the page: an APK from the site is asked nothing.
 * Google's policy on ratings forbids rewards and forced or deceptive
 * pop-ups, not a plain request; its advice for a button is this very page.
 *
 * A month at least lies between the two. On a TV the own request goes first:
 * nobody has seen the card work there, and Google Play hides its card from
 * whoever has rated already, so one person is not asked twice. On a phone
 * the card goes first. Settings has "Rate the app" for good, with the same
 * page behind it.
 */
object ReviewPrompt {
    private const val TAG = "ReviewPrompt"
    private const val PLAY_STORE = "com.android.vending"

    /** Google's system feature of a Google TV device (Android TV's Google TV guide). */
    private const val GOOGLE_TV_FEATURE = "com.google.android.feature.AMATI_EXPERIENCE"

    /**
     * Google names phones, tablets and "TVs with Google TV" for its card. It
     * is asked for on a TV with the older Android TV home as well: where
     * Google Play does not show it there, the request fails and nothing
     * shows. False keeps the card to Google TV.
     */
    private const val CARD_ON_ANDROID_TV = true

    fun due(context: Context, now: Long = System.currentTimeMillis()): Rating = UsageMilestones.ratingDue(
        counts = UsageMilestones.load(),
        state = UsageMilestones.RatingState(
            cardAt = Settings.reviewAskedAt,
            panelAt = Settings.ratePanelAt,
            never = Settings.rateNever,
        ),
        now = now,
        panelPossible = canRateInStore(context),
        cardPossible = !Device.isTv || CARD_ON_ANDROID_TV ||
            context.packageManager.hasSystemFeature(GOOGLE_TV_FEATURE),
        panelFirst = Device.isTv,
    )

    /**
     * Asks for a rating the way that is due; whether anything was asked. What was asked and when is read and written
     * off the main thread: on a TV whose storage is busy it took seconds (Xiaomi MOOQ1 and MOSR1, «not responding»
     * as the panel opened).
     */
    suspend fun ask(activity: Activity): Boolean {
        val rating = withContext(Dispatchers.IO) {
            due(activity).also { rating ->
                when (rating) {
                    // Counted as asked before Play answers, and before the panel shows.
                    Rating.Card -> Settings.reviewAskedAt = stamp()
                    Rating.Panel -> Settings.ratePanelAt = stamp()
                    Rating.None -> return@also
                }
                UsageMilestones.save(UsageMilestones.asked(UsageMilestones.load()))
            }
        }
        when (rating) {
            Rating.Card -> launchCard(activity)
            Rating.Panel -> showPanel()
            Rating.None -> return false
        }
        return true
    }

    /**
     * Counted as asked before Play answers: a failure here waits for the next
     * interval too. No Google Play, an install Play does not know, no
     * network: the task fails and the user is told nothing (Google's advice).
     */
    private fun launchCard(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            val manager = ReviewManagerFactory.create(activity)
            manager.requestReviewFlow().addOnCompleteListener { request ->
                if (!request.isSuccessful) {
                    Log.i(TAG, "review flow not available: ${request.exception?.message}")
                    return@addOnCompleteListener
                }
                if (activity.isFinishing || activity.isDestroyed) return@addOnCompleteListener
                try {
                    // Play does not say whether the card showed or what was rated.
                    manager.launchReviewFlow(activity, request.result).addOnCompleteListener {
                        Log.i(TAG, "review flow finished")
                    }
                } catch (e: Exception) {
                    Log.i(TAG, "review flow not shown: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.i(TAG, "review flow not available: ${e.message}")
        }
    }

    /** The app's own request, as a dialog on the phone and the TV (AppMessages). Shown once, whatever the answer. */
    private fun showPanel() = AppMessages.post(AppMessage.RateOffer)

    /**
     * "Rate" on the app's own request and "Rate the app" in Settings: the
     * app's page in Google Play. The own request is not shown after it, and
     * Play's card not for half a year (Play hides it from whoever has rated).
     */
    fun rate(context: Context) {
        val now = stamp()
        Settings.reviewAskedAt = now
        if (Settings.ratePanelAt == 0L) Settings.ratePanelAt = now
        try {
            val page = storePage(context)
            if (context !is Activity) page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(page)
        } catch (e: Exception) {
            Log.w(TAG, "Google Play did not open: ${e.message}")
        }
    }

    /** "Don't ask again": neither the own request nor Play's card from now on. Settings keeps its row. */
    fun never() {
        Settings.rateNever = true
    }

    /**
     * Whether a rating can be given in Google Play on this device: the app
     * came from Google Play and its Play Store opens the app's page. The row
     * in Settings and the app's own request show only then.
     */
    fun canRateInStore(context: Context): Boolean = try {
        installer(context) == PLAY_STORE && storePage(context).resolveActivity(context.packageManager) != null
    } catch (e: Exception) {
        false
    }

    /** The Play Store itself, not another store that answers market:// (Xiaomi's, Huawei's). */
    private fun storePage(context: Context): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${context.packageName}")).setPackage(PLAY_STORE)

    private fun installer(context: Context): String? {
        val packages = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            packages.getInstallSourceInfo(context.packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            packages.getInstallerPackageName(context.packageName)
        }
    }

    /** Never 0, which means "never asked", whatever the clock says. */
    private fun stamp(): Long = System.currentTimeMillis().coerceAtLeast(1L)
}
