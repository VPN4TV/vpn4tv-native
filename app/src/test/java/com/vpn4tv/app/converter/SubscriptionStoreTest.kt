package com.vpn4tv.app.converter

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A refreshed subscription that lists the same servers in another order leaves a running tunnel alone
 * (SubscriptionUpdater.store): our server ranks the keys of long subscriptions every few hours, and a reload for
 * it dropped every connection (2026-12-12). Anything else is written and reported as before. Keys and hosts
 * below are made up.
 */
class SubscriptionStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val savedDns = ProxyParser.lastDns

    @After
    fun restoreDns() {
        ProxyParser.lastDns = savedDns
    }

    // The dead test key of ProxyParserTest with one more character each. Every one is a bridge, so its local
    // port follows its place in the subscription: the files of another order differ in more than the order.
    // (Links that go through android.net.Uri do not parse in a unit test; the mark of servers that sing-box runs
    // itself is checked on ProxyConfig objects below.)
    private val payload =
        "AAEBAQtiZWxsLmE0ZS5hcgULdnBuNHR2LXRlc3QGGGNkNzY1OWFmM2QzM2I3NDllMjIwYTcyOAIQYmVsbC5hNGUuYXI6ODQ0MwwOVlBONFRWIFRUIHRlc3Q"
    private val ee = "tt://?${payload}E#EE1"
    private val al = "tt://?${payload}L#AL2"
    private val sg = "tt://?${payload}S#SG10"
    private val ttUs = "tt://?$payload#US10T"
    private val ttDe = "tt://?${payload}A#DE11T"

    private fun body(vararg links: String) = links.joinToString("\n")

    private fun path() = File(folder.root, "1.json").absolutePath

    private fun store(body: String, running: Boolean) =
        SubscriptionUpdater.store(body, path(), portBase = 30000) { running }

    private fun files(): Map<String, String> =
        folder.root.listFiles()!!.filter { !it.name.endsWith(".servers") }.associate { it.name to it.readText() }

    private fun outbounds(): List<String> {
        val all = JSONObject(File(path()).readText()).getJSONArray("outbounds")
        return (0 until all.length()).map { all.getJSONObject(it).getString("tag") }
    }

    @Test
    fun theLinksAreParsedAsTheTestExpects() {
        assertEquals(listOf("EE1", "US10T", "AL2", "DE11T"), ProxyParser.parseSubscription(body(ee, ttUs, al, ttDe)).map { it.tag })
    }

    @Test
    fun anotherOrderOfTheSameServersLeavesARunningTunnelAlone() {
        store(body(ee, ttUs, al, ttDe), running = false)
        val before = files()

        val stored = store(body(ttDe, al, ttUs, ee), running = true)

        assertTrue(stored.reordered)
        assertFalse(stored.configChanged)
        assertFalse(stored.bridgesChanged)
        assertEquals(before, files())
    }

    @Test
    fun anotherOrderIsWrittenWhenTheTunnelIsDown() {
        store(body(ee, ttUs, al, ttDe), running = false)
        val before = files()

        val stored = store(body(ttDe, al, ttUs, ee), running = false)

        assertFalse(stored.reordered)
        assertTrue(stored.configChanged)
        // The bridges' ports follow the order, so the sidecar and the config changed together.
        assertTrue(stored.bridgesChanged)
        assertNotEquals(before, files())
        assertEquals(listOf("DE11T", "AL2", "US10T", "EE1"), outbounds().filter { it in setOf("EE1", "US10T", "AL2", "DE11T") })
    }

    @Test
    fun theOrderKeptForARunningTunnelIsWrittenByTheNextRefreshThatFindsItDown() {
        store(body(ee, al, sg), running = false)
        assertTrue(store(body(sg, al, ee), running = true).reordered)
        assertEquals(listOf("EE1", "AL2", "SG10"), outbounds().filter { it in setOf("EE1", "AL2", "SG10") })

        val stored = store(body(sg, al, ee), running = false)

        assertTrue(stored.configChanged)
        assertEquals(listOf("SG10", "AL2", "EE1"), outbounds().filter { it in setOf("EE1", "AL2", "SG10") })
    }

    @Test
    fun orderAfterOrderKeepsARunningTunnel() {
        store(body(ee, al, sg), running = false)
        val before = files()

        assertTrue(store(body(sg, al, ee), running = true).reordered)
        assertTrue(store(body(al, sg, ee), running = true).reordered)
        val same = store(body(ee, al, sg), running = true)

        // Back to the order on the storage: nothing to tell apart.
        assertFalse(same.reordered)
        assertFalse(same.configChanged)
        assertEquals(before, files())
    }

    @Test
    fun aServerAddedIsAChangeForARunningTunnel() {
        store(body(ee, al), running = false)

        val stored = store(body(sg, ee, al), running = true)

        assertFalse(stored.reordered)
        assertTrue(stored.configChanged)
        assertTrue("SG10" in outbounds())
    }

    @Test
    fun aServerRemovedIsAChangeForARunningTunnel() {
        store(body(ee, al, sg), running = false)

        val stored = store(body(al, ee), running = true)

        assertFalse(stored.reordered)
        assertTrue(stored.configChanged)
        assertFalse("SG10" in outbounds())
    }

    @Test
    fun aServerWithOtherSettingsUnderTheSameNameIsAChange() {
        store(body(ee, al), running = false)

        val stored = store(body(al, ee.replace("${payload}E", "${payload}X")), running = true)

        assertFalse(stored.reordered)
        assertTrue(stored.bridgesChanged)
        assertTrue(files().values.any { it.contains("${payload}X") })
    }

    @Test
    fun aKeyOfAnotherBridgeAmongTheSameServersIsAChange() {
        store(body(ee, al), running = false)

        val stored = store(body(al, "ssconf://keys.example.net/ssconf/abc", ee), running = true)

        assertFalse(stored.reordered)
        assertTrue(stored.configChanged)
        assertTrue(stored.bridgesChanged)
    }

    @Test
    fun filesFromBeforeTheRecordReloadOnceAndAreKnownAfterThat() {
        // An install updated from a version without the record: the files are there, the record is not.
        store(body(ee, ttUs, al), running = false)
        File(ConfigGenerator.serversRecordPath(path())).delete()

        val first = store(body(al, ttUs, ee), running = true)
        assertFalse(first.reordered)
        assertTrue(first.configChanged)

        assertTrue(store(body(ee, al, ttUs), running = true).reordered)
    }

    @Test
    fun aRefreshThatBringsNothingNewWritesTheMissingRecord() {
        store(body(ee, ttUs, al), running = false)
        File(ConfigGenerator.serversRecordPath(path())).delete()

        val same = store(body(ee, ttUs, al), running = true)
        assertFalse(same.configChanged)
        assertFalse(same.reordered)

        assertTrue(store(body(al, ee, ttUs), running = true).reordered)
    }

    @Test
    fun filesSomethingElseRewroteAreNotTakenForTheRecordedOnes() {
        store(body(ee, al), running = false)
        val written = File(path()).readText()
        // An import, the repair at a start or the upgrade of saved configs writes the files without the record.
        File(path()).writeText(written.replace("\"info\"", "\"debug\""))
        assertNotEquals(written, File(path()).readText())

        val stored = store(body(al, ee), running = true)

        assertFalse(stored.reordered)
        assertTrue(stored.configChanged)
        assertFalse(File(path()).readText().contains("\"debug\""))
    }

    @Test
    fun aSidecarSomethingElseRewroteIsNotTakenForTheRecordedOne() {
        store(body(ee, al), running = false)
        val sidecar = File(ConfigGenerator.ttSidecarPath(path()))
        sidecar.writeText(sidecar.readText() + " ")

        val stored = store(body(al, ee), running = true)

        assertFalse(stored.reordered)
        assertTrue(stored.bridgesChanged)
    }

    @Test
    fun theMarkOfServersDoesNotDependOnTheirOrder() {
        fun mark(vararg links: String) =
            ConfigGenerator.serversMark(ProxyParser.parseSubscription(body(*links)), portBase = 30000)

        assertEquals(mark(ee, ttUs, al, ttDe), mark(ttDe, al, ttUs, ee))
        assertNotEquals(mark(ee, ttUs, al), mark(ee, ttUs, al, ttDe))
        assertNotEquals(mark(ee, al), mark(ee.replace("${payload}E", "${payload}X"), al))
        // The same servers from another base of the bridge ports are other files.
        assertNotEquals(
            mark(ee, ttUs),
            ConfigGenerator.serversMark(ProxyParser.parseSubscription(body(ee, ttUs)), portBase = 31000),
        )
    }

    @Test
    fun theMarkCoversServersSingBoxRunsItselfAndEveryBridge() {
        fun native(tag: String, password: String = "secret") = ProxyConfig(
            tag = tag, type = "shadowsocks", server = "192.0.2.30", serverPort = 8388,
            outbound = JSONObject()
                .put("type", "shadowsocks").put("tag", tag).put("server", "192.0.2.30").put("server_port", 8388)
                .put("method", "aes-256-gcm").put("password", password),
        )
        fun outline(tag: String) = ProxyConfig(
            tag = tag, type = "shadowsocks", server = "192.0.2.10", serverPort = 8388, outbound = JSONObject(),
            outlineUrl = "ss://Y2hhY2hhMjAtaWV0Zi1wb2x5MTMwNTpzZWNyZXQ@192.0.2.10:8388/?outline=1&prefix=%16%03%01#$tag",
        )
        fun awg(tag: String) = ProxyConfig(
            tag = tag, type = "wireguard", server = "192.0.2.20", serverPort = 51820, outbound = JSONObject(),
            awgIni = "[Interface]\nPrivateKey = x\nAddress = 10.8.1.2/32\n\n[Peer]\nPublicKey = y\nEndpoint = 192.0.2.20:51820\n",
        )
        fun trustTunnel(tag: String) = ProxyConfig(
            tag = tag, type = "trusttunnel", server = "", serverPort = 0, outbound = JSONObject(), ttUrl = "tt://?AAEB$tag",
        )
        // Generating changes the proxies: a new list for every mark.
        fun mark(order: List<Int>, password: String = "secret"): String {
            val all = listOf(
                native("SS1", password), outline("OL1"), native("SS2"), awg("AWG1"), outline("OL2"), trustTunnel("TT1"),
                trustTunnel("TT2"),
            )
            return ConfigGenerator.serversMark(order.map { all[it] }, portBase = 30000)
        }
        val asListed = mark(listOf(0, 1, 2, 3, 4, 5, 6))

        assertEquals(asListed, mark(listOf(6, 4, 5, 3, 2, 1, 0)))
        assertEquals(asListed, mark(listOf(2, 0, 4, 1, 6, 5, 3)))
        assertNotEquals(asListed, mark(listOf(0, 1, 2, 3, 4, 5)))
        assertNotEquals(asListed, mark(listOf(0, 1, 2, 3, 4, 5, 6), password = "other"))

        // The files themselves do follow the order: that is what a reload was for.
        fun files(order: List<Int>): ConfigGenerator.Result {
            val all = listOf(native("SS1"), outline("OL1"), native("SS2"), outline("OL2"))
            return ConfigGenerator.generateFull(order.map { all[it] }, portBase = 30000)
        }
        assertNotEquals(files(listOf(0, 1, 2, 3)).singboxJson, files(listOf(3, 2, 1, 0)).singboxJson)
        assertNotEquals(files(listOf(0, 1, 2, 3)).outlineJson, files(listOf(3, 2, 1, 0)).outlineJson)
    }

    @Test
    fun theMarkOfFilesIsTheMarkOfWhatWasWritten() {
        val result = ConfigGenerator.generateFull(ProxyParser.parseSubscription(body(ee, ttUs)), portBase = 30000)
        ConfigGenerator.writeAll(path(), result)

        assertEquals(ConfigGenerator.mark(result), ConfigGenerator.filesMark(path()))
        assertEquals(null, ConfigGenerator.filesMark(File(folder.root, "none.json").absolutePath))
    }

    @Test(expected = SubscriptionUpdater.EmptyKeyException::class)
    fun aSubscriptionWithoutServersIsStillAnEmptyKey() {
        store("", running = false)
    }

    @Test
    fun aKeyThatCannotBeWrittenLeavesTheOldOneWhole() {
        val path = path()
        SubscriptionUpdater.store(body(ee, al), path, portBase = 30_000) { false }
        val files = folder.root.listFiles()!!.associate { it.name to it.readText() }
        assertTrue(files.keys.toString(), files.size >= 3)
        // No new file can be made: what a full storage does. (A file written in place would still be opened, and cut.)
        assertTrue(folder.root.setWritable(false))
        try {
            assertTrue(runCatching { SubscriptionUpdater.store(body(sg, ttUs, ttDe), path, portBase = 30_000) { false } }.isFailure)
        } finally {
            folder.root.setWritable(true)
        }
        assertEquals(files, folder.root.listFiles()!!.associate { it.name to it.readText() })
        // Nothing of the way there stays behind once it works again.
        SubscriptionUpdater.store(body(sg, ttUs, ttDe), path, portBase = 30_000) { false }
        assertEquals(files.keys, folder.root.listFiles()!!.map { it.name }.toSet())
        assertNotEquals(files["1.json"], File(path).readText())
    }
}
