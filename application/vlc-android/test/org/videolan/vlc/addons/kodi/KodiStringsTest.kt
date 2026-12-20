package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

class KodiStringsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun lines(vararg text: String) = text.joinToString("\n") + "\n"

    // ---- the .po format ------------------------------------------------------------------------------------------------------

    @Test
    fun anEntryWithoutATranslationShowsItsEnglishText() {
        val po = KodiPo.parse(lines("msgctxt \"#30000\"", "msgid \"Search\"", "msgstr \"\""))
        assertEquals("Search", po.strings[30000])
        assertEquals(1, po.strings.size)
        assertEquals(0, po.skipped)
    }

    @Test
    fun aTranslationWinsOverTheEnglishText() {
        val po = KodiPo.parse(lines("msgctxt \"#30001\"", "msgid \"Search\"", "msgstr \"Cerca\""))
        assertEquals("Cerca", po.strings[30001])
    }

    @Test
    fun textOnSeveralLinesIsJoined() {
        val po = KodiPo.parse(
            lines(
                "msgctxt \"#30002\"",
                "msgid \"\"",
                "\"Show the \"",
                "\"next episode\"",
                "msgstr \"\"",
                "\"Mostra \"",
                "\"il prossimo\""
            )
        )
        assertEquals("Mostra il prossimo", po.strings[30002])
        val english = KodiPo.parse(lines("msgctxt \"#30002\"", "msgid \"\"", "\"Show the \"", "\"next episode\"", "msgstr \"\""))
        assertEquals("Show the next episode", english.strings[30002])
    }

    @Test
    fun theEscapesOfAPoFileAreResolved() {
        val po = KodiPo.parse(
            lines(
                "msgctxt \"#30003\"",
                "msgid \"one\\ntwo\\tthree \\\"quoted\\\" back\\\\slash\"",
                "msgstr \"\""
            )
        )
        assertEquals("one\ntwo\tthree \"quoted\" back\\slash", po.strings[30003])
    }

    @Test
    fun anEscapeThatIsNotKnownKeepsItsLetterAndAnEndingBackslashIsKept() {
        val po = KodiPo.parse(lines("msgctxt \"#30004\"", "msgid \"a\\qb\"", "msgstr \"\"", "", "msgctxt \"#30005\"", "msgid \"end\\\"", "msgstr \"\""))
        assertEquals("aqb", po.strings[30004])
        assertNotNull(po.strings[30005])
    }

    @Test
    fun theHeaderGivesTheLanguage() {
        val po = KodiPo.parse(
            lines(
                "# Kodi Media Center language file",
                "msgid \"\"",
                "msgstr \"\"",
                "\"Project-Id-Version: plugin.video.test\\n\"",
                "\"Language: it_IT\\n\"",
                "\"Content-Type: text/plain; charset=UTF-8\\n\"",
                "\"PO-Revision-Date: 2026-01-02 10:30:15+0000\\n\"",
                "",
                "msgctxt \"#30000\"",
                "msgid \"Hello\"",
                "msgstr \"Ciao\""
            )
        )
        assertEquals("2026-01-02 10:30:15+0000", po.header["PO-Revision-Date"])
        assertEquals("it_IT", po.header["Language"])
        assertEquals("text/plain; charset=UTF-8", po.header["Content-Type"])
        assertEquals("Ciao", po.strings[30000])
        assertEquals(1, po.strings.size)
    }

    @Test
    fun theTextsOfTheAddOnItselfAreKeptApart() {
        val po = KodiPo.parse(
            lines(
                "msgctxt \"Addon Summary\"",
                "msgid \"Watch things\"",
                "msgstr \"\"",
                "",
                "msgctxt \"Addon Description\"",
                "msgid \"A longer text\"",
                "msgstr \"Un testo piu lungo\"",
                "",
                "msgctxt \"Addon Disclaimer\"",
                "msgid \"Use at your own risk\"",
                "msgstr \"\""
            )
        )
        assertEquals("Watch things", po.meta["Addon Summary"])
        assertEquals("Un testo piu lungo", po.meta["Addon Description"])
        assertEquals("Use at your own risk", po.meta["Addon Disclaimer"])
        assertTrue(po.strings.isEmpty())
    }

    @Test
    fun commentsAndObsoleteEntriesAreIgnored() {
        val po = KodiPo.parse(
            lines(
                "#. Label of the search button",
                "#: resources/lib/x.py:12",
                "#, fuzzy",
                "msgctxt \"#30010\"",
                "msgid \"Search\"",
                "msgstr \"\"",
                "",
                "#~ msgctxt \"#30011\"",
                "#~ msgid \"Gone\"",
                "#~ msgstr \"\""
            )
        )
        assertEquals(mapOf(30010 to "Search"), po.strings)
    }

    @Test
    fun entriesWithoutABlankLineBetweenThemAreStillSeparate() {
        val po = KodiPo.parse(
            lines(
                "msgctxt \"#30020\"",
                "msgid \"A\"",
                "msgstr \"\"",
                "msgctxt \"#30021\"",
                "msgid \"B\"",
                "msgstr \"bb\"",
                "msgctxt \"#30022\"",
                "msgid \"C\"",
                "msgstr \"\""
            )
        )
        assertEquals(mapOf(30020 to "A", 30021 to "bb", 30022 to "C"), po.strings)
    }

    @Test
    fun theFirstFormOfAPluralIsTheOneThatIsUsed() {
        val po = KodiPo.parse(
            lines(
                "msgctxt \"#30030\"",
                "msgid \"1 item\"",
                "msgid_plural \"many items\"",
                "msgstr[0] \"un elemento\"",
                "msgstr[1] \"molti elementi\"",
                "\"che continuano\""
            )
        )
        assertEquals("un elemento", po.strings[30030])
    }

    @Test
    fun windowsLineEndingsAndASpaceBeforeTheTextAreFine() {
        val text = "msgctxt \"#30040\"\r\nmsgid   \"Spaced\"  \r\nmsgstr \"\"\r\n\r\nmsgctxt \"#30041\"\r\nmsgid \"Two\"\r\nmsgstr \"\"\r\n"
        val po = KodiPo.parse(text)
        assertEquals(mapOf(30040 to "Spaced", 30041 to "Two"), po.strings)
    }

    @Test
    fun anEntryThatIsNotUsableIsCountedAndTheOthersAreKept() {
        val po = KodiPo.parse(
            lines(
                "msgctxt \"#abc\"",
                "msgid \"not a number\"",
                "msgstr \"\"",
                "",
                "msgctxt \"Some Other Context\"",
                "msgid \"unknown\"",
                "msgstr \"\"",
                "",
                "msgid \"no context at all\"",
                "msgstr \"\"",
                "",
                "msgctxt \"#30050\"",
                "msgid \"\"",
                "msgstr \"\"",
                "",
                "msgctxt \"#1234567890\"",
                "msgid \"too many digits\"",
                "msgstr \"\"",
                "",
                "msgctxt \"#30051\"",
                "msgid \"fine\"",
                "msgstr \"\""
            )
        )
        assertEquals(mapOf(30050 to "", 30051 to "fine"), po.strings)
        assertEquals(4, po.skipped)
    }

    @Test
    fun aStringWithNoTextIsAnEmptyLabelNotAMissingOne() {
        val table = KodiPo.parse(lines("msgctxt \"#30276\"", "msgid \"\"", "msgstr \"\""))
        assertEquals("", table.strings[30276])
        assertEquals(0, table.skipped)
    }

    @Test
    fun garbageIsSkippedWithoutAnError() {
        val po = KodiPo.parse("???\n\"stray text\"\nmsgwhat \"x\"\nmsgctxt \"#30060\"\nmsgid \"ok\"\nmsgstr \"\"\n\u0000\u0001\n")
        assertEquals("ok", po.strings[30060])
        assertEquals(0, KodiPo.parse("").strings.size)
        assertEquals(0, KodiPo.parse("\n\n\n").strings.size)
    }

    @Test
    fun aMissingClosingQuoteEndsTheString() {
        val po = KodiPo.parse(lines("msgctxt \"#30070\"", "msgid \"open end", "msgstr \"\""))
        assertEquals("open end", po.strings[30070])
    }

    @Test
    fun aLineWithOnlyAQuoteIsAnEmptyText() {
        val po = KodiPo.parse(lines("msgctxt \"#30071\"", "msgid \"", "\"", "\"tail\"", "msgstr \"\""))
        assertEquals("tail", po.strings[30071])
    }

    @Test
    fun aStringThatIsTooLongIsLeftOut() {
        val big = "x".repeat(KodiPo.MAX_STRING + 1)
        val po = KodiPo.parse(
            lines(
                "msgctxt \"#30080\"", "msgid \"$big\"", "msgstr \"\"", "",
                "msgctxt \"#30081\"", "msgid \"short\"", "msgstr \"\"", "",
                "msgctxt \"#30082\"", "msgid \"short\"", "msgstr \"$big\""
            )
        )
        assertNull(po.strings[30080])
        assertEquals("short", po.strings[30081])
        assertNull(po.strings[30082])
        assertEquals(2, po.skipped)
    }

    @Test
    fun aStringJustUnderTheLimitIsKept() {
        val text = "y".repeat(KodiPo.MAX_STRING)
        val po = KodiPo.parse(lines("msgctxt \"#30090\"", "msgid \"$text\"", "msgstr \"\""))
        assertEquals(KodiPo.MAX_STRING, po.strings[30090]?.length)
    }

    @Test
    fun aStringOnManyLinesIsStoppedAtTheLimitToo() {
        val sb = StringBuilder()
        sb.append("msgctxt \"#30091\"\nmsgid \"\"\n")
        repeat(KodiPo.MAX_STRING / 100 + 5) { sb.append('"').append("z".repeat(100)).append("\"\n") }
        sb.append("msgstr \"\"\n\nmsgctxt \"#30092\"\nmsgid \"after\"\nmsgstr \"\"\n")
        val po = KodiPo.parse(sb.toString())
        assertNull(po.strings[30091])
        assertEquals("after", po.strings[30092])
    }

    @Test
    fun noMoreThanTheEntryLimitIsRead() {
        val sb = StringBuilder()
        for (i in 0 until KodiPo.MAX_ENTRIES + 20) sb.append("msgctxt \"#").append(30000 + i).append("\"\nmsgid \"x\"\nmsgstr \"\"\n\n")
        val po = KodiPo.parse(sb.toString())
        assertEquals(KodiPo.MAX_ENTRIES, po.strings.size)
        assertNull(po.strings[30000 + KodiPo.MAX_ENTRIES])
    }

    // ---- Kodi's markup -------------------------------------------------------------------------------------------------------

    @Test
    fun theMarkupOfKodiIsTakenOut() {
        assertEquals("Bold red green\nnext", KodiMarkup.plain("[B]Bold[/B] [COLOR red]red[/COLOR] [COLOR 0xFF00FF00]green[/COLOR][CR]next"))
        assertEquals("a b c d", KodiMarkup.plain("[I]a[/I] [LIGHT]b[/LIGHT] [UPPERCASE]c[/UPPERCASE] [CAPITALIZE]d[/CAPITALIZE]"))
    }

    @Test
    fun squareBracketsThatAreNotMarkupStay() {
        assertEquals("[1080p] [HD] x[1]", KodiMarkup.plain("[1080p] [HD] x[1]"))
        assertEquals("[COLOR", KodiMarkup.plain("[COLOR"))
        assertEquals("plain", KodiMarkup.plain("plain"))
        assertEquals("", KodiMarkup.plain(""))
    }

    // ---- the language that fits ----------------------------------------------------------------------------------------------

    @Test
    fun theFolderNameOfAPhoneLanguage() {
        assertEquals("it_it", KodiStrings.codeOf(Locale("it", "IT")))
        assertEquals("pt", KodiStrings.codeOf(Locale("pt")))
        assertEquals("en_gb", KodiStrings.codeOf(Locale.forLanguageTag("en-GB")))
        assertEquals("zh_cn", KodiStrings.codeOf(Locale.forLanguageTag("zh-Hans-CN")))
    }

    @Test
    fun theLanguageThatFitsIsPicked() {
        val both = listOf("en_gb", "it_it")
        assertEquals("it_it", KodiStrings.pick(both, "it_it"))
        assertEquals("it_it", KodiStrings.pick(both, "it-IT"))
        assertEquals("it_it", KodiStrings.pick(both, "IT_it"))
        assertEquals("it_it", KodiStrings.pick(both, "it_ch"))
        assertEquals("it_it", KodiStrings.pick(both, "it"))
        assertEquals("en_gb", KodiStrings.pick(both, "fr_fr"))
        assertEquals("en_gb", KodiStrings.pick(both, null))
        assertEquals("en_gb", KodiStrings.pick(both, ""))
        assertNull(KodiStrings.pick(emptyList(), "it_it"))
    }

    @Test
    fun withoutBritishEnglishAnotherEnglishOrTheFirstOneIsUsed() {
        assertEquals("en_us", KodiStrings.pick(listOf("de_de", "en_us"), "fr_fr"))
        assertEquals("en", KodiStrings.pick(listOf("de_de", "en"), null))
        assertEquals("de_de", KodiStrings.pick(listOf("de_de", "fr_fr"), "es_es"))
    }

    @Test
    fun aRegionOfTheSameLanguageIsPreferredByName() {
        assertEquals("pt_pt", KodiStrings.pick(listOf("pt_br", "pt_pt"), "pt"))
        assertEquals("pt_br", KodiStrings.pick(listOf("pt_br", "pt_pt"), "pt_br"))
        assertEquals("zh_cn", KodiStrings.pick(listOf("en_gb", "zh_cn", "zh_tw"), "zh"))
        assertEquals("sr_rs@latin", KodiStrings.pick(listOf("en_gb", "sr_rs@latin"), "sr_rs@latin"))
    }

    // ---- reading from an add-on's folder -------------------------------------------------------------------------------------

    private fun language(addon: File, code: String, text: String) {
        val file = File(addon, "resources/language/resource.language.$code/strings.po")
        file.parentFile.mkdirs()
        file.writeText(text, Charsets.UTF_8)
    }

    private val english = lines(
        "msgid \"\"", "msgstr \"\"", "\"Language: en_GB\\n\"", "",
        "msgctxt \"Addon Summary\"", "msgid \"Watch things\"", "msgstr \"\"", "",
        "msgctxt \"#30000\"", "msgid \"Search\"", "msgstr \"\"", "",
        "msgctxt \"#30001\"", "msgid \"[B]Settings[/B]\"", "msgstr \"\"", "",
        "msgctxt \"#30002\"", "msgid \"Only in English\"", "msgstr \"\""
    )

    private val italian = lines(
        "msgid \"\"", "msgstr \"\"", "\"Language: it_IT\\n\"", "",
        "msgctxt \"Addon Summary\"", "msgid \"Watch things\"", "msgstr \"Guarda cose\"", "",
        "msgctxt \"#30000\"", "msgid \"Search\"", "msgstr \"Cerca\"", "",
        "msgctxt \"#30001\"", "msgid \"[B]Settings[/B]\"", "msgstr \"[B]Impostazioni[/B]\""
    )

    @Test
    fun anAddOnWithoutLanguageFilesHasAnEmptyTable() {
        val addon = temp.newFolder("plugin.video.none")
        val table = KodiStrings.load(addon, "it_it")
        assertNull(table.language)
        assertEquals(0, table.size)
        assertNull(table.get(30000))
        assertNull(table.meta("Addon Summary"))
        assertTrue(KodiStrings.codes(addon).isEmpty())
    }

    @Test
    fun theLanguageOfThePhoneIsReadAndEnglishFillsTheGaps() {
        val addon = temp.newFolder("plugin.video.two")
        language(addon, "en_gb", english)
        language(addon, "it_it", italian)
        assertEquals(listOf("en_gb", "it_it"), KodiStrings.codes(addon))

        val it = KodiStrings.load(addon, "it_it")
        assertEquals("it_it", it.language)
        assertEquals("Cerca", it.get(30000))
        assertEquals("[B]Impostazioni[/B]", it.get(30001))
        assertEquals("Impostazioni", it.plain(30001))
        assertEquals("Only in English", it.get(30002))
        assertEquals("Guarda cose", it.meta("Addon Summary"))
        assertEquals(3, it.size)

        val other = KodiStrings.load(addon, "fr_fr")
        assertEquals("en_gb", other.language)
        assertEquals("Search", other.get(30000))
        assertEquals("Settings", other.plain(30001))
        assertEquals("Watch things", other.meta("Addon Summary"))
        assertNull(other.get(99999))
        assertNull(other.plain(99999))
    }

    @Test
    fun aBrokenOrOversizedFileFallsBackToEnglish() {
        val addon = temp.newFolder("plugin.video.big")
        language(addon, "en_gb", english)
        val file = File(addon, "resources/language/resource.language.it_it/strings.po")
        file.parentFile.mkdirs()
        RandomAccessFile(file, "rw").use { it.setLength(KodiStrings.MAX_FILE_BYTES + 1) }
        assertNull(KodiStrings.read(addon, "it_it"))
        val table = KodiStrings.load(addon, "it_it")
        assertEquals("it_it", table.language)
        assertEquals("Search", table.get(30000))
    }

    @Test
    fun aFileJustUnderTheSizeLimitIsRead() {
        val addon = temp.newFolder("plugin.video.limit")
        val file = File(addon, "resources/language/resource.language.en_gb/strings.po")
        file.parentFile.mkdirs()
        RandomAccessFile(file, "rw").use { it.setLength(KodiStrings.MAX_FILE_BYTES) }
        assertNotNull(KodiStrings.read(addon, "en_gb"))
    }

    @Test
    fun textInAnyLanguageAndAByteOrderMarkAreRead() {
        val addon = temp.newFolder("plugin.video.utf")
        val file = File(addon, "resources/language/resource.language.en_gb/strings.po")
        file.parentFile.mkdirs()
        file.writeBytes(
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                lines("msgctxt \"#30000\"", "msgid \"Più veloce – 日本語\"", "msgstr \"\"").toByteArray(Charsets.UTF_8)
        )
        assertEquals("Più veloce – 日本語", KodiStrings.load(addon, null).get(30000))
    }

    @Test
    fun foldersThatAreNotLanguageFilesAreNotListed() {
        val addon = temp.newFolder("plugin.video.odd")
        language(addon, "en_gb", english)
        File(addon, "resources/language/resource.language.de_de").mkdirs() // no strings.po inside
        // these have a strings.po, and are left out only because their names are not a language code
        language(addon, "xx yy", english)
        language(addon, "EN_GB", english)
        language(addon, "a", english)
        language(addon, "toolonglanguage_xx", english)
        language(addon, "it_it@", english)
        File(addon, "resources/language/other").mkdirs()
        File(addon, "resources/language/resource.language.fr_fr").writeText("a plain file, not a folder")
        assertEquals(listOf("en_gb"), KodiStrings.codes(addon))
        assertNull(KodiStrings.read(addon, "../../x"))
        assertNull(KodiStrings.read(addon, "de_de"))
        assertFalse(KodiStrings.codes(File(addon, "missing")).isNotEmpty())
    }

    // EVLC: add-on engine: the engine gets the whole table
    @Test
    fun theWholeTableCanBeRead() {
        val addon = temp.newFolder("plugin.video.all")
        language(addon, "en_gb", english)
        assertEquals(mapOf(30000 to "Search", 30001 to "[B]Settings[/B]", 30002 to "Only in English"), KodiStrings.load(addon, "en_gb").all())
        assertTrue(KodiStringTable.EMPTY.all().isEmpty())
    }
}
