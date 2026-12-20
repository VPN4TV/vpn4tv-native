package com.vpn4tv.app.bg

import com.vpn4tv.app.bg.UsageMilestones.Counts
import com.vpn4tv.app.bg.UsageMilestones.Rating
import com.vpn4tv.app.bg.UsageMilestones.RatingState
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.TimeZone

// The days of use the tile and widget offers and the Play rating wait for.
class UsageMilestonesTest {
    private val day = 24L * 60 * 60 * 1000

    @Test
    fun aDayCountsOnceHoweverManyConnects() {
        var c = Counts()
        repeat(3) { c = UsageMilestones.connected(c, 100) }
        assertEquals(1, c.connectDays)
        assertEquals(1, c.cleanDays)
        c = UsageMilestones.connected(c, 101)
        assertEquals(2, c.connectDays)
        assertEquals(2, c.cleanDays)
    }

    @Test
    fun onlyTheFirstConnectOfADayIsItsFirst() {
        var c = Counts()
        assertEquals(true, UsageMilestones.firstOfDay(c, 100))
        c = UsageMilestones.connected(c, 100)
        // A second connect the same day: somebody fixing a stuck VPN is not asked for a rating.
        assertEquals(false, UsageMilestones.firstOfDay(c, 100))
        assertEquals(true, UsageMilestones.firstOfDay(c, 101))
        // A failed start does not make the next connect of that day a second one.
        c = UsageMilestones.failed(c, 101)
        assertEquals(true, UsageMilestones.firstOfDay(c, 101))
    }

    @Test
    fun aFailedStartStartsTheCleanDaysAgainAndSpoilsItsDay() {
        var c = Counts()
        for (d in 1L..4L) c = UsageMilestones.connected(c, d)
        c = UsageMilestones.failed(c, 5)
        c = UsageMilestones.connected(c, 5)
        assertEquals(5, c.connectDays)
        assertEquals(0, c.cleanDays)
        c = UsageMilestones.connected(c, 6)
        assertEquals(1, c.cleanDays)
    }

    private fun cleanDays(n: Int): Counts {
        var c = Counts()
        for (d in 1L..n) c = UsageMilestones.connected(c, d)
        return c
    }

    private fun due(
        counts: Counts,
        state: RatingState,
        now: Long,
        panelPossible: Boolean = true,
        cardPossible: Boolean = true,
        tv: Boolean = false,
    ) = UsageMilestones.ratingDue(counts, state, now, panelPossible, cardPossible, panelFirst = tv)

    @Test
    fun aRatingWaitsForFiveCleanDays() {
        val now = 1_000L * day
        for (tv in listOf(false, true)) {
            assertEquals(Rating.None, due(cleanDays(4), RatingState(), now, tv = tv))
        }
        assertEquals(Rating.Card, due(cleanDays(5), RatingState(), now))
        assertEquals(Rating.Panel, due(cleanDays(5), RatingState(), now, tv = true))
    }

    @Test
    fun whereOneWayIsNotPossibleTheOtherIsAsked() {
        val now = 1_000L * day
        // An APK from the site, or no Play Store: no own request, on a TV either.
        assertEquals(Rating.Card, due(cleanDays(5), RatingState(), now, panelPossible = false, tv = true))
        // A device Google's card is kept from: the own request, on a phone too.
        assertEquals(Rating.Panel, due(cleanDays(5), RatingState(), now, cardPossible = false))
        assertEquals(Rating.None, due(cleanDays(5), RatingState(), now, panelPossible = false, cardPossible = false))
    }

    @Test
    fun theCardComesBackAfterHalfAYear() {
        val now = 1_000L * day
        // Asked: five more clean days, and not within half a year. No own request here (an APK from the site).
        val state = RatingState(cardAt = now)
        assertEquals(Rating.None, due(UsageMilestones.asked(cleanDays(5)), state, now, panelPossible = false))
        assertEquals(Rating.None, due(cleanDays(5), state, now + 179 * day, panelPossible = false))
        assertEquals(Rating.Card, due(cleanDays(5), state, now + 180 * day, panelPossible = false))
    }

    @Test
    fun onAPhoneTheOwnRequestFollowsTheCardAMonthLaterAndOnlyOnce() {
        val now = 1_000L * day
        val afterCard = RatingState(cardAt = now)
        assertEquals(Rating.None, due(cleanDays(5), afterCard, now + 29 * day))
        assertEquals(Rating.Panel, due(cleanDays(5), afterCard, now + 30 * day))
        // Shown a month after the card: never again, and the card keeps its half a year.
        val afterBoth = afterCard.copy(panelAt = now + 30 * day)
        assertEquals(Rating.None, due(cleanDays(5), afterBoth, now + 179 * day))
        assertEquals(Rating.Card, due(cleanDays(5), afterBoth, now + 180 * day))
        // The card again: still no second own request, half a year or ten years on.
        val cardAgain = afterBoth.copy(cardAt = now + 180 * day)
        assertEquals(Rating.None, due(cleanDays(5), cardAgain, now + 300 * day))
        assertEquals(Rating.Card, due(cleanDays(5), cardAgain, now + 3_650 * day))
    }

    @Test
    fun onATvTheCardFollowsTheOwnRequestAMonthLater() {
        val now = 1_000L * day
        // "Not now" on the own request: the card, not before a month.
        val notNow = RatingState(panelAt = now)
        assertEquals(Rating.None, due(cleanDays(5), notNow, now + 29 * day, tv = true))
        assertEquals(Rating.Card, due(cleanDays(5), notNow, now + 30 * day, tv = true))
        // "Rate" counts as the card asked for: half a year.
        val rated = RatingState(panelAt = now, cardAt = now)
        assertEquals(Rating.None, due(cleanDays(5), rated, now + 179 * day, tv = true))
        assertEquals(Rating.Card, due(cleanDays(5), rated, now + 180 * day, tv = true))
    }

    @Test
    fun nothingIsAskedAfterDoNotAskAgain() {
        val now = 1_000L * day
        for (tv in listOf(false, true)) {
            assertEquals(Rating.None, due(cleanDays(50), RatingState(never = true), now, tv = tv))
            assertEquals(Rating.None, due(cleanDays(50), RatingState(panelAt = 1, never = true), now, tv = tv))
        }
    }

    @Test
    fun aClockSetBackAsksForNothingNew() {
        val now = 1_000L * day
        // The card was asked for "in the future": the clock went back since.
        assertEquals(Rating.None, due(cleanDays(5), RatingState(cardAt = now + 400 * day), now))
        assertEquals(Rating.None, due(cleanDays(5), RatingState(panelAt = now + 400 * day), now, tv = true))
    }

    @Test
    fun theDayIsTheLocalCalendarDay() {
        val moscow = TimeZone.getTimeZone("Europe/Moscow") // UTC+3
        // 2026-11-07 22:30 UTC is already 2026-11-08 in Moscow.
        val millis = java.util.GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            clear(); set(2026, java.util.Calendar.NOVEMBER, 7, 22, 30)
        }.timeInMillis
        assertEquals(UsageMilestones.localDay(millis, TimeZone.getTimeZone("UTC")) + 1, UsageMilestones.localDay(millis, moscow))
    }
}
