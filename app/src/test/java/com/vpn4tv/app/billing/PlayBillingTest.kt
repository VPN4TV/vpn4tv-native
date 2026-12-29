package com.vpn4tv.app.billing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who buys in Play, the trial's days, and the head's answers to a purchase (the contract of 2026-12-03). */
class PlayBillingTest {
    @Test
    fun russiaAndIndiaKeepTheBot() {
        assertFalse(PlayBilling.buysInPlay("RU"))
        assertFalse(PlayBilling.buysInPlay("IN"))
        assertFalse(PlayBilling.buysInPlay("in"))
        // Play has not answered: the bot, as before.
        assertFalse(PlayBilling.buysInPlay(""))
        assertTrue(PlayBilling.buysInPlay("AR"))
        assertTrue(PlayBilling.buysInPlay("DE"))
    }

    @Test
    fun whereTheKeyIsBoughtIsToldToTheBot() {
        val id = "0a1b"
        // In Play: the bot offers to set up and keeps its prices back.
        assertEquals("gp_0a1b", PlayBilling.botStart("DE", id, ""))
        assertEquals("&src=gp", PlayBilling.pollSource("DE"))
        // Play sells nothing in Iran: the bot, with its prices, and no purchase in Play offered.
        assertFalse(PlayBilling.buysInPlay("IR"))
        assertEquals("nb_0a1b", PlayBilling.botStart("IR", id, ""))
        assertEquals("nb_0a1b", PlayBilling.botStart("ir", id, ""))
        assertEquals("&src=nb", PlayBilling.pollSource("IR"))
        // Cuba, Sudan and China: the same.
        for (country in listOf("CU", "SD", "CN")) {
            assertFalse(PlayBilling.buysInPlay(country))
            assertEquals("nb_0a1b", PlayBilling.botStart(country, id, ""))
            assertEquals("&src=nb", PlayBilling.pollSource(country))
        }
        // South Sudan (SS) is another country: it buys in Play as before.
        assertEquals("gp_0a1b", PlayBilling.botStart("SS", id, ""))
        // Russia, India, and a Play that has not answered: the bot as it always was, no mark.
        for (country in listOf("RU", "IN", "")) {
            assertEquals(id, PlayBilling.botStart(country, id, ""))
            assertEquals("", PlayBilling.pollSource(country))
        }
    }

    @Test
    fun theVersionFollowsTheId() {
        assertEquals("_v5-9-0-a28", PlayBilling.appMark("5.9.0", 28))
        assertEquals("_v5-8-10-a34", PlayBilling.appMark("5.8.10", 34))
        // The level is not known: the version alone.
        assertEquals("_v5-9-0", PlayBilling.appMark("5.9.0", 0))
        // A build of ours with a word behind the numbers: the numbers.
        assertEquals("_v5-9-0-a36", PlayBilling.appMark("5.9.0-beta2", 36))
        // Nothing the bot would not take for a version: it would not know the id either.
        for (other in listOf("", "dev", "5.9", "v5.9.0", "5.9.1000", "125.9.0")) assertEquals("", PlayBilling.appMark(other, 28))
    }

    /** The bot's own rule for the link (parseStart of the head, 2026-12-28): the id must come out whole. */
    @Test
    fun theBotFindsTheIdInFrontOfTheVersion() {
        val behind = Regex("""_v(\d{1,2}-\d{1,2}-\d{1,3})(?:-a(\d{1,2}))?$""")
        val id = "3f2504e0-4f89-41d3-9a0c-0305e82c3301"
        for ((country, mark) in listOf("RU" to "", "" to "", "DE" to "gp_", "IR" to "nb_")) {
            val start = PlayBilling.botStart(country, id, PlayBilling.appMark("5.8.10", 34))
            assertTrue("$start: Telegram's limit", start.length <= 64)
            assertTrue("$start: Telegram's characters", start.matches(Regex("[A-Za-z0-9_-]+")))
            val found = behind.find(start)!!
            assertEquals(mark + id, start.substring(0, found.range.first))
            assertEquals("5-8-10", found.groupValues[1])
            assertEquals("34", found.groupValues[2])
        }
        // This very build tells its version too.
        assertTrue(behind.containsMatchIn(PlayBilling.botStart("RU", id)))
    }

    @Test
    fun trialDays() {
        assertEquals(3, PlayBilling.days("P3D"))
        assertEquals(7, PlayBilling.days("P1W"))
        assertEquals(10, PlayBilling.days("P1W3D"))
        assertEquals(0, PlayBilling.days("P1M"))
    }

    @Test
    fun theHeadsAnswers() {
        val key = PlayKeys.outcomeOf(200, """{"key":"https://api.vpn4tv.com/configs/1/ab","expiresAt":"2026-12-10T00:00:00Z","state":"active","orderId":"GPA.1234-5678"}""")
        assertEquals(PlayKeys.Outcome.Key("https://api.vpn4tv.com/configs/1/ab", "2026-12-10T00:00:00Z", "active", "GPA.1234-5678"), key)
        assertEquals(PlayKeys.Outcome.Pending, PlayKeys.outcomeOf(202, """{"state":"pending"}"""))
        assertEquals(PlayKeys.Outcome.Gone("on_hold", null), PlayKeys.outcomeOf(410, """{"reason":"on_hold"}"""))
        assertEquals(PlayKeys.Outcome.Refused("bad_token"), PlayKeys.outcomeOf(400, """{"reason":"bad_token"}"""))
        assertTrue(PlayKeys.outcomeOf(503, """{"reason":"google_unavailable"}""") is PlayKeys.Outcome.RetryLater)
        assertTrue(PlayKeys.outcomeOf(429, "") is PlayKeys.Outcome.RetryLater)
        // A 200 without a key is not taken for one.
        assertTrue(PlayKeys.outcomeOf(200, "{}") is PlayKeys.Outcome.RetryLater)
    }
}
