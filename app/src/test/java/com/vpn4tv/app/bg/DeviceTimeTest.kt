package com.vpn4tv.app.bg

import com.vpn4tv.app.converter.ConfigGenerator
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The device's time requests past the tunnel, and what a clock set anew means. */
class DeviceTimeTest {
    private fun rule(json: String) = JSONObject(json)
    private fun rules(vararg items: String) = JSONArray().apply { items.forEach { put(rule(it)) } }

    private val sniff = """{"action":"sniff"}"""
    private val hijack = """{"protocol":"dns","action":"hijack-dns"}"""
    private val proxies = """{"outbound":"any","server":"dns-direct"}"""
    private val noHints = """{"query_type":["HTTPS","SVCB"],"action":"reject"}"""
    private val fake = """{"query_type":["A","AAAA"],"server":"dns-fakeip"}"""
    /** A rule that asks the tunnel for the names of UDP flows: ours up to 5.9.1, or one of a config of the user's own. */
    private val resolve = """{"network":"udp","action":"resolve","server":"dns-remote","strategy":"prefer_ipv4"}"""

    private fun config(route: JSONArray, dnsRules: JSONArray): String = JSONObject()
        .put("dns", JSONObject()
            .put("servers", JSONArray()
                .put(rule("""{"type":"https","tag":"dns-remote","server":"8.8.8.8","detour":"select"}"""))
                .put(rule("""{"type":"udp","tag":"dns-direct","server":"9.9.9.9"}""")))
            .put("rules", dnsRules))
        .put("outbounds", JSONArray()
            .put(rule("""{"type":"selector","tag":"select","outbounds":["a"]}"""))
            .put(rule("""{"type":"direct","tag":"direct"}""")))
        .put("route", JSONObject().put("rules", route).put("final", "select"))
        .toString()

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
    private fun routeOf(json: String) = JSONObject(json).getJSONObject("route").getJSONArray("rules").objects()
    private fun dnsOf(json: String) = JSONObject(json).getJSONObject("dns").getJSONArray("rules").objects()
    private fun isTime(rule: JSONObject) = rule.toString() == ConfigGenerator.ntpDirectRule().toString()

    /** FakeDNS, and the names of UDP flows resolved through the tunnel by a rule of the route. */
    @Test
    fun timeGoesDirectAheadOfTheResolveThroughTheTunnel() {
        val out = DeviceTime.applyTo(
            config(rules(sniff, hijack, resolve), rules(proxies, noHints, fake)),
            listOf("time.example.com"),
        )
        val route = routeOf(out)
        assertEquals(listOf("sniff", "hijack-dns"), route.take(2).map { it.getString("action") })
        assertTrue(isTime(route[2]))
        assertEquals("resolve", route[3].getString("action"))
        assertEquals(4, route.size)

        val dns = dnsOf(out)
        assertEquals("any", dns[0].getString("outbound"))
        assertEquals("dns-direct", dns[1].getString("server"))
        val names = dns[1].getJSONArray("domain").let { a -> (0 until a.length()).map { a.getString(it) } }
        assertEquals(listOf("time.example.com", "time.android.com", "time.google.com"), names)
        assertEquals("ntp.org", dns[1].getJSONArray("domain_suffix").getString(0))
        assertEquals(listOf("reject", ""), dns.drop(2).map { it.optString("action") })
        assertEquals("dns-fakeip", dns[3].getString("server"))
    }

    /** The rule the generator writes where no proxy carries UDP is the same one: not twice, and still ahead of the refusal. */
    @Test
    fun aProfileThatRefusesUdpKeepsItsOneTimeRule() {
        val out = DeviceTime.applyTo(
            config(rules(sniff, hijack, ConfigGenerator.ntpDirectRule().toString(), ConfigGenerator.udpRejectRule().toString()), rules(proxies)),
            emptyList(),
        )
        val route = routeOf(out)
        assertEquals(1, route.count(::isTime))
        assertEquals("reject", route.last().getString("action"))
        // Its DNS has no FakeDNS, so the names went through the tunnel.
        assertEquals("dns-direct", dnsOf(out)[1].getString("server"))
    }

    @Test
    fun thePinnedNamesOfTheServersStayFirst() {
        val pinned = """{"domain":["a.example"],"server":"dns-hosts"}"""
        val dns = dnsOf(DeviceTime.applyTo(config(rules(sniff, hijack), rules(pinned, proxies, noHints, fake)), emptyList()))
        assertEquals("dns-hosts", dns[0].getString("server"))
        assertEquals("any", dns[1].getString("outbound"))
        assertTrue(dns[2].has("domain_suffix"))
    }

    @Test
    fun noDnsRulesAtAll() {
        val root = JSONObject(config(rules(sniff, hijack), rules()))
        root.getJSONObject("dns").remove("rules")
        assertEquals(1, dnsOf(DeviceTime.applyTo(root.toString(), emptyList())).size)
    }

    /** A config imported as it is, with no outbound or server of these names, is not ours to change. */
    @Test
    fun aForeignConfigIsLeftAlone() {
        val foreign = """{"dns":{"servers":[{"tag":"google","server":"8.8.8.8"}]},"outbounds":[{"type":"direct","tag":"direct"}],"route":{"rules":[]}}"""
        assertSame(foreign, DeviceTime.applyTo(foreign, emptyList()))
        val noDns = """{"outbounds":[{"type":"direct","tag":"direct"}]}"""
        assertSame(noDns, DeviceTime.applyTo(noDns, emptyList()))
    }

    /** Every fixture of the app's own generator takes the rule, and Russia direct still finds its place after it. */
    @Test
    fun russiaDirectAppliesAfterIt() {
        val base = config(rules(sniff, hijack, resolve), rules(proxies, noHints, fake))
        val out = RussiaDirect.apply(DeviceTime.applyTo(base, emptyList()), RussiaDirect.Options())
        assertTrue(out.state, out.applied)
        val dns = dnsOf(out.json)
        assertTrue(dns[1].has("domain_suffix") && dns[1].getString("server") == "dns-direct")
        assertTrue(isTime(routeOf(out.json)[2]))
    }

    @Test
    fun hostNamesOfTheTimeServers() {
        assertEquals(
            listOf("time.android.com", "time.google.com", "2.android.pool.ntp.org"),
            DeviceTime.hosts(listOf("ntp://time.android.com", "Time.Google.com:123|ntp://2.android.pool.ntp.org:123/", "time.android.com.")),
        )
        // An address needs no lookup, and what is no host name must not get into a rule.
        assertEquals(emptyList<String>(), DeviceTime.hosts(listOf("216.239.35.0", "ntp://[2001:4860:4806::]:123", "", "localhost", "a b.c", "-x.y")))
    }

    @Test
    fun aClockBeforeTheBuildIsWrong() {
        val built = 1_798_000_000_000L
        assertTrue(DeviceTime.wrong(now = built - 1, built = built))
        assertFalse(DeviceTime.wrong(now = built, built = built))
        // No git where it was built: never said.
        assertFalse(DeviceTime.wrong(now = 0, built = 0))
    }

    @Test
    fun onlyAJumpOfADayCounts() {
        val day = 86_400_000L
        assertFalse(DeviceTime.bigShift(1000, 1000 + day - 1))
        assertTrue(DeviceTime.bigShift(1000, 1000 + day))
        assertTrue(DeviceTime.bigShift(1000 + 300 * day, 1000))
        assertEquals("the clock was set: it was 203 days behind", DeviceTime.shiftWords(0, 203 * day + 5))
        assertEquals("the clock was set: it was 1 day ahead", DeviceTime.shiftWords(day, 0))
    }
}
