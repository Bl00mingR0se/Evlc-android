package org.videolan.vlc.addons.kodi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KodiManifestParserTest {
    private val otaku = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<addon id="plugin.video.otaku" name="Otaku" provider-name="TeamOtaku" version="5.3.6">
  <requires>
    <import addon="xbmc.python" version="3.0.1"/>
    <import addon="script.module.beautifulsoup4"/>
    <import addon="script.module.inputstreamhelper"/>
    <import addon="script.module.pyqrcode"/>
    <import addon="context.otaku" version="1.0.34"/>
  </requires>
  <extension library="default.py" point="xbmc.python.pluginsource">
        <provides>video</provides>
  </extension>
  <extension point="xbmc.service" library="service.py"/>
  <extension point="xbmc.addon.metadata">
    <reuselanguageinvoker>false</reuselanguageinvoker> <!-- a comment -->
    <summary lang="en">Otaku video plugin</summary>
    <description lang="en">Long text</description>
    <assets>
      <icon>icon.png</icon>
      <fanart>fanart.jpg</fanart>
      <screenshot>resources/screenshots/screenshot-01.jpg</screenshot>
    </assets>
  </extension>
</addon>"""

    private fun ok(text: String): KodiManifest {
        val result = KodiManifestParser.parse(text.toByteArray())
        assertTrue("expected Ok but got ${(result as? KodiManifestResult.Invalid)?.reason}", result is KodiManifestResult.Ok)
        return (result as KodiManifestResult.Ok).manifest
    }

    private fun invalid(bytes: ByteArray): String {
        val result = KodiManifestParser.parse(bytes)
        assertTrue("expected Invalid", result is KodiManifestResult.Invalid)
        return (result as KodiManifestResult.Invalid).reason
    }

    @Test
    fun theReferenceAddonIsRead() {
        val m = ok(otaku)
        assertEquals("plugin.video.otaku", m.id)
        assertEquals("Otaku", m.name)
        assertEquals("5.3.6", m.version)
        assertEquals("TeamOtaku", m.provider)
        assertEquals("Otaku video plugin", m.summary)
        assertEquals("default.py", m.pluginLibrary)
        assertTrue(m.isPlugin)
        assertEquals(listOf("video"), m.provides)
        assertTrue(m.hasService)
        assertEquals("icon.png", m.icon)
        assertEquals("fanart.jpg", m.fanart)
        assertEquals(
            listOf("xbmc.python", "script.module.beautifulsoup4", "script.module.inputstreamhelper", "script.module.pyqrcode", "context.otaku"),
            m.requires.map { it.id }
        )
        assertEquals("3.0.1", m.requires[0].version)
        assertNull(m.requires[1].version)
        assertEquals("1.0.34", m.requires[4].version)
        assertTrue(m.requires.none { it.optional })
    }

    @Test
    fun optionalImportsAreMarked() {
        val m = ok(TestSupport.addonXml("plugin.video.test", requires = listOf("script.module.a", "script.module.b@2.0?")))
        val b = m.requires.first { it.id == "script.module.b" }
        assertTrue(b.optional)
        assertEquals("2.0", b.version)
        assertFalse(m.requires.first { it.id == "script.module.a" }.optional)
    }

    @Test
    fun aModuleWithoutAMainFileIsNotAPlugin() {
        val m = ok(TestSupport.addonXml("script.module.thing", plugin = null))
        assertFalse(m.isPlugin)
        assertNull(m.pluginLibrary)
    }

    @Test
    fun importsThatAreNotIdsAreLeftOut() {
        val text = """<addon id="plugin.video.test" version="1.0.0"><requires><import addon="bad id"/><import addon="script.module.ok"/></requires></addon>"""
        assertEquals(listOf("script.module.ok"), ok(text).requires.map { it.id })
    }

    @Test
    fun aDoctypeOrEntityIsRefused() {
        assertTrue(invalid("""<?xml version="1.0"?><!DOCTYPE addon [<!ENTITY x "y">]><addon id="plugin.video.test" version="1.0.0"/>""".toByteArray()).contains("DOCTYPE"))
        assertTrue(invalid("""<!ENTITY x "y"><addon id="plugin.video.test" version="1.0.0"/>""".toByteArray()).contains("DOCTYPE"))
    }

    @Test
    fun brokenFilesAreRefused() {
        invalid(ByteArray(0))
        invalid("<addon id=\"plugin.video.test\" version=\"1.0.0\">".toByteArray())
        invalid("not xml at all".toByteArray())
        invalid("<other id=\"plugin.video.test\" version=\"1.0.0\"/>".toByteArray())
        // UTF-16 has zero bytes in it
        invalid("<addon id=\"plugin.video.test\" version=\"1.0.0\"/>".toByteArray(Charsets.UTF_16LE))
    }

    @Test
    fun badIdsAndVersionsAreRefused() {
        invalid("<addon id=\"x\" version=\"1.0.0\"/>".toByteArray())
        invalid("<addon id=\"plugin.video.test\" version=\"\"/>".toByteArray())
        invalid("<addon id=\"../evil\" version=\"1.0.0\"/>".toByteArray())
    }

    @Test
    fun aMainFileThatLeavesTheFolderIsRefused() {
        invalid(TestSupport.addonXml("plugin.video.test", plugin = "../x.py").toByteArray())
        invalid(TestSupport.addonXml("plugin.video.test", plugin = "/abs.py").toByteArray())
    }

    @Test
    fun aHugeFileIsRefusedBeforeItIsParsed() {
        val big = ByteArray(KodiRules.MAX_ADDON_XML_BYTES + 1) { ' '.code.toByte() }
        assertTrue(invalid(big).contains("bigger"))
    }

    // EVLC: add-on engine: a module add-on names the folder that other add-ons import from
    @Test
    fun aModuleNamesItsLibraryFolder() {
        fun library(attribute: String): String? =
            ok("<addon id=\"script.module.x\" version=\"1.0.0\"><extension point=\"xbmc.python.module\"$attribute/></addon>").moduleLibrary
        assertEquals("lib", library(" library=\"lib\""))
        assertEquals("lib", library(" library=\"lib/\""))
        assertEquals("resources/lib", library(" library=\"resources/lib\""))
        assertEquals("", library(" library=\".\""))
        assertEquals("", library(""))
        assertNull(library(" library=\"../x\""))
        assertNull(library(" library=\"/abs\""))
        // an add-on that is no module has none, and a module is no plugin
        assertNull(ok(otaku).moduleLibrary)
        assertFalse(ok("<addon id=\"script.module.x\" version=\"1.0.0\"><extension point=\"xbmc.python.module\" library=\"lib\"/></addon>").isPlugin)
    }
}
