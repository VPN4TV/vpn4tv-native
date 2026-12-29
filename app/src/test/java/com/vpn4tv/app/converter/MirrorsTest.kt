package com.vpn4tv.app.converter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** The signed list of mirrors: docs/mirrors.md of the server, agreed on 2026-12-28. */
class MirrorsTest {
    private fun pair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val main = pair()
    private val reserve = pair()
    private val stranger = pair()
    private fun KeyPair.spki() = Base64.getEncoder().encodeToString(public.encoded)
    private val url = Base64.getUrlEncoder().withoutPadding()

    private fun sign(json: String, key: KeyPair): Pair<String, String> {
        val d = url.encodeToString(json.toByteArray())
        val s = Signature.getInstance("SHA256withECDSA").run { initSign(key.private); update(d.toByteArray()); sign() }
        return d to url.encodeToString(s)
    }

    private fun list(json: String, key: KeyPair = main): Mirrors.Listing? =
        sign(json, key).let { (d, s) -> Mirrors.check(d, s, main.spki(), reserve.spki()) }

    private fun seq(n: Long, key: KeyPair = main) = list("""{"seq":$n,"hosts":[]}""", key)!!

    @Test
    fun theListOfTheBuildIsSignedAndHasADoor() {
        val built = Mirrors.check(Mirrors.BUILT_IN_D, Mirrors.BUILT_IN_S)
        assertNotNull("write it anew: its signature is not good", built)
        assertTrue(built!!.hosts.isNotEmpty())
        assertTrue(built.hosts.all { it.base.startsWith("https://") && it.host.isNotEmpty() })
        assertTrue(built.seq >= 1798467702)
    }

    @Test
    fun aChangedListIsNone() {
        val (d, s) = Mirrors.BUILT_IN_D to Mirrors.BUILT_IN_S
        assertNull(Mirrors.check(d.replaceRange(20, 21, if (d[20] == 'A') "B" else "A"), s))
        assertNull(Mirrors.check(d, s.dropLast(4) + "AAAA"))
        assertNull(Mirrors.check("", ""))
        assertNull("another key", list("""{"seq":5,"hosts":[]}""", stranger))
    }

    @Test
    fun theFileIsFoundInWhateverItIsWrappedIn() {
        val file = """{"v":1,"d":"${Mirrors.BUILT_IN_D}","s":"${Mirrors.BUILT_IN_S}"}"""
        val document = """{"name":"projects/x/documents/m/list","fields":{"j":{"stringValue":"${file.replace("\"", "\\\"")}"}},"createTime":"2026-12-28"}"""
        for (answer in listOf(file, "$file\n", document, "junk before $file and after")) assertNotNull(answer.take(30), Mirrors.find(answer))
        for (answer in listOf("", "{}", """{"v":2,"d":"a","s":"b"}""", "<html>403</html>")) assertNull(Mirrors.find(answer))
    }

    @Test
    fun whatIsNotUnderstoodIsPassedOverOneByOne() {
        val listing = list(
            """{"seq":7,"new":{"a":1},"hosts":[
                {"u":"https://one.example","ip":["192.0.2.1","2001:db8::1","300.1.1.1","x",5],"later":true},
                {"u":"http://plain.example"}, {"u":"https://"}, {"u":5}, "text", null, {"ip":["192.0.2.2"]},
                {"u":"https://two.example:8443/way/","ip":[]}, {"u":"https://user@three.example"}, {"u":"https://four.example/?q=1"}
               ],"lists":["https://list.example/m.json","ftp://no",7]}""",
        )!!
        assertEquals(
            listOf(Mirrors.Mirror("https://one.example", listOf("192.0.2.1")), Mirrors.Mirror("https://two.example:8443/way", emptyList())),
            listing.hosts,
        )
        assertEquals("two.example", listing.hosts[1].host)
        assertEquals(listOf("https://list.example/m.json"), listing.lists)
        assertFalse(listing.byReserve)
        assertTrue("an empty list is a good one: the last door taken back", list("""{"seq":8,"hosts":[]}""")!!.hosts.isEmpty())
        assertNull("no number", list("""{"hosts":[]}"""))
        assertNull("not a list at all", list("""[1,2]"""))
    }

    @Test
    fun theNewestListWins() {
        assertEquals(9L, Mirrors.choose(seq(5), listOf(seq(7), seq(9), seq(8)))!!.seq)
        assertEquals("an older one than the app has is not taken", 5L, Mirrors.choose(seq(5), listOf(seq(3), seq(4)))!!.seq)
        assertEquals("nothing came", 5L, Mirrors.choose(seq(5), emptyList())!!.seq)
        assertEquals(3L, Mirrors.choose(null, listOf(seq(3)))!!.seq)
        assertNull(Mirrors.choose(null, emptyList()))
    }

    @Test
    fun theReserveKeyTakesAStolenMainKeyBack() {
        val thief = seq(999_999)
        val ours = seq(10, reserve)
        assertTrue(ours.byReserve)
        assertEquals("among those that came together", 10L, Mirrors.choose(seq(5), listOf(thief, ours))!!.seq)
        assertEquals("the thief's was kept already", 10L, Mirrors.choose(thief, listOf(ours))!!.seq)
        assertEquals("and none of the main key is taken after it", 10L, Mirrors.choose(ours, listOf(seq(1_000_000)))!!.seq)
        assertEquals(11L, Mirrors.choose(ours, listOf(seq(1_000_000), seq(11, reserve)))!!.seq)
    }

    @Test
    fun thePausesBetweenQuestions() {
        assertEquals("after a success", 600_000L, Mirrors.pauseMs(0))
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 480_000L, 600_000L, 600_000L), (1..7).map(Mirrors::pauseMs))
        assertEquals(600_000L, Mirrors.pauseMs(1000))
    }
}
