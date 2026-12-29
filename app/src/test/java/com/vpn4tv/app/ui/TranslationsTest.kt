package com.vpn4tv.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every language the app is built with has every string, with the same format
 * arguments as the English one: a %1$s lost in a translation crashes the screen
 * that formats it, and a missing string shows English in the middle of another
 * language. A regional folder beside its language folder (values-pt-rPT beside
 * values-pt) holds only the strings that differ, the rest comes from the
 * language folder.
 */
class TranslationsTest {
    // Unit tests run in the module's folder.
    private val res = File("src/main/res")

    private class Strings(val texts: Map<String, String>, val fixed: Set<String>)

    private fun load(file: File): Strings {
        val text = file.readText()
        val texts = mutableMapOf<String, String>()
        val fixed = mutableSetOf<String>()
        Regex("""<string\b([^>]*)>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL).findAll(text).forEach { m ->
            val name = Regex("""name="([^"]+)"""").find(m.groupValues[1])!!.groupValues[1]
            texts[name] = m.groupValues[2]
            if (m.groupValues[1].contains("translatable=\"false\"")) fixed += name
        }
        Regex("""<plurals\b[^>]*name="([^"]+)"[^>]*>(.*?)</plurals>""", RegexOption.DOT_MATCHES_ALL).findAll(text).forEach { m ->
            // the form every language has stands for the plural
            val other = Regex("""<item quantity="other">(.*?)</item>""", RegexOption.DOT_MATCHES_ALL).find(m.groupValues[2])
            texts["plurals/" + m.groupValues[1]] = other?.groupValues?.get(1) ?: ""
        }
        return Strings(texts, fixed)
    }

    /** %1$s, %2$d … and the unnumbered %s, %d in their order. */
    private fun arguments(text: String): List<String> {
        var auto = 0
        return Regex("""%(?:(\d+)\$)?[-#+ 0,(]*\d*(?:\.\d+)?([sdfxXc])""").findAll(text)
            .map { (it.groupValues[1].ifEmpty { (++auto).toString() }) + it.groupValues[2] }
            .toSortedSet().toList()
    }

    private val languages: List<String>
        get() = res.listFiles().orEmpty()
            .filter { it.name.startsWith("values-") && File(it, "strings.xml").isFile }
            .map { it.name.removePrefix("values-") }.sorted()

    @Test
    fun theLanguagesOfTheBuildAreTheFoldersWithStrings() {
        val filters = Regex("""localeFilters \+= listOf\(([^)]*)\)""").find(File("build.gradle.kts").readText())!!
            .groupValues[1].split(",").map { it.trim().trim('"') }.filter { it != "en" }.sorted()
        assertEquals(filters, languages)
    }

    @Test
    fun everyLanguageHasEveryStringWithTheSameArguments() {
        val english = load(File(res, "values/strings.xml"))
        val needed = english.texts.keys - english.fixed
        assertTrue(languages.size >= 9)
        for (language in languages) {
            val own = load(File(res, "values-$language/strings.xml"))
            val parent = File(res, "values-${language.substringBefore("-r")}/strings.xml")
                .takeIf { language.contains("-r") && it.isFile }?.let { load(it) }
            val missing = needed - own.texts.keys - (parent?.texts?.keys ?: emptySet())
            assertTrue("$language misses $missing", missing.isEmpty())
            val unknown = own.texts.keys - english.texts.keys
            assertTrue("$language has strings English does not: $unknown", unknown.isEmpty())
            for ((name, text) in own.texts) {
                assertEquals("$language $name", arguments(english.texts.getValue(name)), arguments(text))
            }
        }
    }

    /** Where Play gives no trial, the purchase screen speaks of none: the same line without its second sentence. */
    @Test
    fun theRenewalLineWithoutATrialIsTheOneWithItCutShort() {
        for (folder in languages.map { "values-$it" } + "values") {
            val texts = load(File(res, "$folder/strings.xml")).texts
            val plain = texts["play_renews"] ?: continue
            val whole = texts.getValue("play_renews_trial")
            assertTrue("$folder: $plain", whole.startsWith(plain) && whole.length > plain.length + 10)
        }
    }

    @Test
    fun portugueseOfPortugalOnlyOverridesTheLanguageFolder() {
        val brazilian = load(File(res, "values-pt/strings.xml")).texts
        val european = load(File(res, "values-pt-rPT/strings.xml")).texts
        assertTrue(european.isNotEmpty())
        for ((name, text) in european) {
            assertTrue("pt-rPT repeats values-pt in $name", brazilian[name] != text)
        }
        assertEquals("Ligar", european["action_connect"])
        assertEquals("Conectar", brazilian["action_connect"])
    }
}
