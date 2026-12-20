package com.vpn4tv.app.bg

import com.vpn4tv.app.database.Settings
import java.util.TimeZone

/**
 * Days of use, for what waits for them: the offers of the Quick Settings
 * tile and of the home-screen widget, and the requests for a rating in
 * Google Play. Counted from every start, whatever started it.
 */
object UsageMilestones {
    /** A rating is asked for after this many days with a connect and no failed start in between. */
    const val CLEAN_DAYS_FOR_REVIEW = 5

    /** Google Play's card is not asked for again within this time (Google Play has its own limit on top). */
    const val REVIEW_INTERVAL_MS = 180L * 24 * 60 * 60 * 1000

    /** Between the app's own request and Google Play's card, whichever came first. */
    const val RATING_GAP_MS = 30L * 24 * 60 * 60 * 1000

    /** The way a rating is asked for. */
    enum class Rating {
        None,

        /** Google Play's own card over the app (In-App Review). */
        Card,

        /** The app's own request, whose button opens the app's page in Google Play. */
        Panel,
    }

    data class RatingState(
        /** When Google Play's card was last asked for, 0 never; "Rate" in the app counts too. */
        val cardAt: Long = 0,
        /** When the app's own request was shown, 0 never. */
        val panelAt: Long = 0,
        /** "Don't ask again". */
        val never: Boolean = false,
    )

    /** The widget is offered once the VPN has been connected on this many different days. */
    const val CONNECT_DAYS_FOR_WIDGET = 3

    data class Counts(
        /** Days with at least one connect, ever. */
        val connectDays: Int = 0,
        val lastConnectDay: Long = -1,
        /** Days with a connect since the last failed start or the last rating request. */
        val cleanDays: Int = 0,
        /** A failed start marks its day too: a connect later that day does not make it clean. */
        val lastCleanDay: Long = -1,
    )

    fun connected(counts: Counts, today: Long): Counts {
        var c = counts
        if (c.lastConnectDay != today) c = c.copy(connectDays = c.connectDays + 1, lastConnectDay = today)
        if (c.lastCleanDay != today) c = c.copy(cleanDays = c.cleanDays + 1, lastCleanDay = today)
        return c
    }

    fun failed(counts: Counts, today: Long): Counts = counts.copy(cleanDays = 0, lastCleanDay = today)

    /** Whether a connect on [today] is the day's first: [counts] as they were before it. */
    fun firstOfDay(counts: Counts, today: Long): Boolean = counts.lastConnectDay != today

    /**
     * The last start connected, and it was its day's first connect. A
     * rating is asked for at such a connect only: a second connect the same
     * day is often somebody trying to make a stuck VPN work.
     */
    @Volatile
    var firstConnectOfDay = false
        private set

    /**
     * What to ask for a rating with at [now], if anything. Either way waits
     * for the clean days, and for a month after the other one. The app's own
     * request shows once and only where Google Play can take the rating
     * ([panelPossible]); Google Play's card every half a year where it works
     * ([cardPossible]). Both due: the own request first on a TV
     * ([panelFirst]), where nobody has seen the card work and Google Play
     * hides it from whoever has rated already; the card first on a phone.
     * Nothing after "Don't ask again".
     */
    fun ratingDue(
        counts: Counts,
        state: RatingState,
        now: Long,
        panelPossible: Boolean,
        cardPossible: Boolean,
        panelFirst: Boolean,
    ): Rating {
        if (state.never || counts.cleanDays < CLEAN_DAYS_FOR_REVIEW) return Rating.None
        // A clock set back (a TV before its first time sync) asks for nothing.
        fun passed(since: Long, interval: Long) = since == 0L || now - since >= interval
        val panel = panelPossible && state.panelAt == 0L && passed(state.cardAt, RATING_GAP_MS)
        val card = cardPossible && passed(state.cardAt, REVIEW_INTERVAL_MS) && passed(state.panelAt, RATING_GAP_MS)
        return when {
            panel && card -> if (panelFirst) Rating.Panel else Rating.Card
            panel -> Rating.Panel
            card -> Rating.Card
            else -> Rating.None
        }
    }

    /** A rating was asked for: the clean days count from zero again. */
    fun asked(counts: Counts): Counts = counts.copy(cleanDays = 0)

    /** The local calendar day of [millis], as days since 1970-01-01. */
    fun localDay(millis: Long, zone: TimeZone = TimeZone.getDefault()): Long =
        Math.floorDiv(millis + zone.getOffset(millis), 24L * 60 * 60 * 1000)

    fun record(outcome: BoxService.StartOutcome, now: Long = System.currentTimeMillis()) {
        val today = localDay(now)
        val counts = load()
        firstConnectOfDay = outcome == BoxService.StartOutcome.Connected && firstOfDay(counts, today)
        save(
            when (outcome) {
                BoxService.StartOutcome.Connected -> connected(counts, today)
                BoxService.StartOutcome.Failed -> failed(counts, today)
            },
        )
    }

    fun load(): Counts = Counts(
        connectDays = Settings.usageConnectDays,
        lastConnectDay = Settings.usageLastConnectDay,
        cleanDays = Settings.usageCleanDays,
        lastCleanDay = Settings.usageLastCleanDay,
    )

    fun save(counts: Counts) {
        Settings.usageConnectDays = counts.connectDays
        Settings.usageLastConnectDay = counts.lastConnectDay
        Settings.usageCleanDays = counts.cleanDays
        Settings.usageLastCleanDay = counts.lastCleanDay
    }
}
