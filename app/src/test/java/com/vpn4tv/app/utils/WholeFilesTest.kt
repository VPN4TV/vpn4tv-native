package com.vpn4tv.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WholeFilesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun file(name: String) = File(folder.root, name)
    private fun contents() = folder.root.listFiles()!!.filter { it.isFile }.associate { it.name to it.readText() }

    @Test
    fun aFileIsReplacedWholeOrNotAtAll() {
        file("7.json").writeText("old")
        WholeFiles.write(file("7.json"), "new content")
        // The rename cannot replace a directory: it stays, and no temporary file is left.
        val blocker = file("8.json").apply { mkdirs() }
        assertTrue(runCatching { WholeFiles.write(blocker, "x") }.isFailure)
        assertTrue(blocker.isDirectory)
        assertEquals(mapOf("7.json" to "new content"), contents())
    }

    @Test
    fun filesThatBelongTogetherChangeTogether() {
        file("1.json").writeText("config")
        file("1.json.xray.json").writeText("bridge")
        WholeFiles.writeAll(listOf(file("1.json.xray.json") to null, file("1.json.tt.json") to "tt", file("1.json") to "config 2"))
        assertEquals(mapOf("1.json" to "config 2", "1.json.tt.json" to "tt"), contents())
        assertFalse(file("1.json.xray.json").exists())
    }

    @Test
    fun oneThatCannotBeWrittenLeavesTheOthersAsTheyWere() {
        file("1.json").writeText("config")
        file("1.json.xray.json").writeText("bridge")
        val before = contents()
        // The last of them has nowhere to go: its folder is not there.
        val lost = File(file("no such folder"), "1.json")
        assertTrue(runCatching {
            WholeFiles.writeAll(listOf(file("1.json.xray.json") to null, file("1.json") to "config 2", lost to "x"))
        }.isFailure)
        assertEquals(before, contents())
    }

    @Test
    fun whatAPowerCutLeftBehindIsWrittenOver() {
        file("1.json").writeText("config")
        file("1.json.upgrade.tmp").writeText("half of a conf")
        WholeFiles.write(file("1.json"), "config 2")
        assertEquals(mapOf("1.json" to "config 2"), contents())
    }
}
