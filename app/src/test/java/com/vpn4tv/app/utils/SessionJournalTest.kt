package com.vpn4tv.app.utils

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SessionJournalTest {
    private lateinit var files: File
    private val minute = 60_000L
    private val launchAt = 1_795_700_000_000L
    private val bootAt = launchAt - 7 * minute

    @Before
    fun setUp() {
        files = Files.createTempDirectory("journal").toFile()
        SessionJournal.reset()
        SupportNotes.clear()
    }

    @After
    fun tearDown() {
        SessionJournal.reset()
        SupportNotes.clear()
        files.deleteRecursively()
    }

    private fun run(text: String) {
        File(files, "support").mkdirs()
        File(files, "support/${SessionJournal.RUN}").writeText(text)
    }

    /** A record as the last run wrote it, [writtenAgo] before this launch. */
    private fun record(vpn: String, notes: List<String>, core: List<String>, writtenAgo: Long, boot: Long = bootAt): String {
        val written = launchAt - writtenAgo
        return (
            listOf(
                "run began: 11-26 17:30:00, app 5.7.0 (57000), process 4242",
                "written: 11-26 17:44:00 ($written)",
                "device up since: 11-26 17:20:00 ($boot)",
                "vpn: $vpn",
                "— notes —",
            ) + notes + "— the core's warnings and errors, newest last —" + core
            ).joinToString("\n") + "\n"
    }

    @Test
    fun theRunAProcessKillEndedIsThePreviousRunWithHowItEnded() {
        run(record("on, started at 11-26 17:39:21", listOf("11-26 17:39:19 — start —", "11-26 17:39:21 started"), listOf("17:44:39 ERROR[0015] dial tcp 127.0.0.127:20340: i/o timeout"), 3 * minute))
        SessionJournal.onLaunch(files, launchAt, bootAt)
        val previous = SessionJournal.previousRun()
        assertTrue(previous.joinToString("\n"), previous.contains("11-26 17:39:21 started"))
        assertTrue(previous.contains("17:44:39 ERROR[0015] dial tcp 127.0.0.127:20340: i/o timeout"))
        val ended = previous.last()
        assertTrue(ended, ended.startsWith("— ended: the app's process ended with the VPN on"))
        assertTrue(ended, ended.contains("between then and this launch, 3 min later"))
        assertFalse(File(files, "support/${SessionJournal.RUN}").exists() && File(files, "support/${SessionJournal.RUN}").readText().contains("17:39:21 started"))
    }

    @Test
    fun aDeviceRestartIsToldApart() {
        run(record("on, started at 11-26 17:39:21", listOf("11-26 17:39:21 started"), emptyList(), 30 * minute, boot = bootAt - 3 * 60 * minute))
        SessionJournal.onLaunch(files, launchAt, bootAt)
        assertTrue(SessionJournal.previousRun().last(), SessionJournal.previousRun().last().startsWith("— ended: the device restarted with the VPN on."))
    }

    @Test
    fun aRunThatStoppedTheVpnSaysSo() {
        run(record("off, stopped at 11-26 17:43:04", listOf("11-26 17:43:04 stopped"), listOf("(none)"), 10 * minute))
        SessionJournal.onLaunch(files, launchAt, bootAt)
        assertTrue(SessionJournal.previousRun().last().startsWith("— ended: the VPN was off; the app's process ended later."))
    }

    @Test
    fun aRunThatDidNothingLeavesThePreviousRunAsItWas() {
        run(record("on, started at 11-26 17:39:21", listOf("11-26 17:39:21 started"), emptyList(), 3 * minute))
        SessionJournal.onLaunch(files, launchAt, bootAt)
        val killed = SessionJournal.previousRun()
        // The app opened after the kill and closed: nothing noted, the VPN never started.
        SessionJournal.reset()
        run(record("not started in this run", emptyList(), listOf("(none)"), minute))
        SessionJournal.onLaunch(files, launchAt + 5 * minute, bootAt)
        assertEquals(killed, SessionJournal.previousRun())
    }

    @Test
    fun theRecordHasTheNotesAndTheCoresProblemsOnly() {
        SessionJournal.onLaunch(files, launchAt, bootAt)
        SessionJournal.coreLines(listOf("17:44:38 INFO outbound/vless[x]: hello", "17:44:39 ERROR[0015] a", "17:44:40 WARN b"))
        repeat(SessionJournal.CORE_LINES + 20) { SessionJournal.coreLines(listOf("17:45:00 ERROR line $it")) }
        SessionJournal.vpn(true, "started", launchAt)
        val text = SessionJournal.record(launchAt, listOf("11-26 17:39:21 started"), (0 until 3).map { "17:45:00 ERROR line $it" }, bootAt)
        val lines = text.lines()
        assertTrue(text, lines[3].startsWith("vpn: on, started at"))
        assertTrue(text, lines.contains("11-26 17:39:21 started"))
        // The kept core lines: warnings and errors, the newest CORE_LINES.
        SessionJournal.writeNow()
        val written = File(files, "support/${SessionJournal.RUN}").readText()
        assertFalse(written, written.contains("INFO outbound"))
        assertFalse(written, written.contains("ERROR line 0\n"))
        assertTrue(written, written.contains("ERROR line ${SessionJournal.CORE_LINES + 19}"))
        assertEquals(SessionJournal.CORE_LINES, written.lines().count { it.contains(" ERROR line ") })
    }

    @Test
    fun twoWritesAtOnceKeepTheRecord() {
        SessionJournal.onLaunch(files, launchAt, bootAt)
        val run = File(files, "support/${SessionJournal.RUN}")
        var lost = 0
        repeat(3000) {
            val other = Thread { SessionJournal.writeNow() }
            other.start()
            SessionJournal.writeNow()
            other.join()
            if (!run.exists()) lost++
        }
        assertEquals("rounds that left no run.txt", 0, lost)
    }

    @Test
    fun aNoteReachesTheStorageSoon() {
        SessionJournal.onLaunch(files, launchAt, bootAt)
        SupportNotes.add("key: https://example.com/… failed: SSLHandshakeException")
        val file = File(files, "support/${SessionJournal.RUN}")
        val deadline = System.currentTimeMillis() + SessionJournal.NOTES_DELAY_MS + 3_000
        while (System.currentTimeMillis() < deadline && !(file.exists() && file.readText().contains("SSLHandshakeException"))) {
            Thread.sleep(100)
        }
        assertTrue(file.exists() && file.readText().contains("SSLHandshakeException"))
    }

    @Test
    fun theReportCarriesThePreviousRunInsideAppTxt() {
        val body = SupportReport.body(
            linkedMapOf("kind" to "user-report"),
            listOf("vpn: stopped"),
            listOf("11-26 17:50:00 — start —"),
            emptyList(),
            null,
            listOf("vpn: on, started at 11-26 17:39:21", "key: https://sub.example/configs/123/salt failed", "— ended: the app's process ended with the VPN on —"),
        )
        val app = body.substringAfter("===== app.txt =====\n").substringBefore("\n\n===== log.txt")
        assertTrue(app, app.contains(SupportReport.PREVIOUS_RUN))
        assertTrue(app, app.contains("key: https://sub.example/… failed"))
        assertTrue(app, app.trimEnd().endsWith("— ended: the app's process ended with the VPN on —"))
        // Still three parts: the analyzer splits on "===== name =====" lines.
        assertEquals(3, Regex("(?m)^===== .+ =====$").findAll(body).count())
    }

    @Test
    fun xraysLinesLoseNamesAndAddressesButTheBridgesOwn() {
        val lines = SupportReport.xrayLines(
            "17:39:30 [Info] app/proxyman/outbound: failed to process outbound traffic > common/retry: [dial tcp 203.0.113.9:443: i/o timeout] (and 3 more times, the last at 17:39:40)\n" +
                "17:39:31 [Warning] failed to handler mux client connection > tcp:www.youtube.com:443 via [2001:db8::1]:8443\n" +
                "17:39:32 [Warning] core: Xray 26.3.27 started\n" +
                "17:39:33 [Info] listening TCP on 127.0.0.127:20340\n",
        )
        assertEquals(4, lines.size)
        assertEquals("xray: 17:39:30 [Info] app/proxyman/outbound: failed to process outbound traffic > common/retry: [dial tcp <address>:443: i/o timeout] (and 3 more times, the last at 17:39:40)", lines[0])
        assertEquals("xray: 17:39:31 [Warning] failed to handler mux client connection > tcp:<name>:443 via [<address>]:8443", lines[1])
        assertEquals("xray: 17:39:32 [Warning] core: Xray 26.3.27 started", lines[2])
        assertEquals("xray: 17:39:33 [Info] listening TCP on 127.0.0.127:20340", lines[3])
    }
}
