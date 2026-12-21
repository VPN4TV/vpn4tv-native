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
        assertEquals("gp_0a1b", PlayBilling.botStart("DE", id))
        assertEquals("&src=gp", PlayBilling.pollSource("DE"))
        // Play sells nothing in Iran: the bot, with its prices, and no purchase in Play offered.
        assertFalse(PlayBilling.buysInPlay("IR"))
        assertEquals("nb_0a1b", PlayBilling.botStart("IR", id))
        assertEquals("nb_0a1b", PlayBilling.botStart("ir", id))
        assertEquals("&src=nb", PlayBilling.pollSource("IR"))
        // Cuba, Sudan and China: the same.
        for (country in listOf("CU", "SD", "CN")) {
            assertFalse(PlayBilling.buysInPlay(country))
            assertEquals("nb_0a1b", PlayBilling.botStart(country, id))
            assertEquals("&src=nb", PlayBilling.pollSource(country))
        }
        // South Sudan (SS) is another country: it buys in Play as before.
        assertEquals("gp_0a1b", PlayBilling.botStart("SS", id))
        // Russia, India, and a Play that has not answered: the bot as it always was, no mark.
        for (country in listOf("RU", "IN", "")) {
            assertEquals(id, PlayBilling.botStart(country, id))
            assertEquals("", PlayBilling.pollSource(country))
        }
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
