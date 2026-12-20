// EVLC: add-on engine (branch py-spike). A local check of AddonInstaller (the engine's unpacking of an add-on that EVLC sends): the real
// zip writer of the main app (KodiEngineZip) on one side, hostile archives on the other. Not part of the Gradle build; run it with
//   /home/claude/work/kodi-local/check-installer.sh     (compiles the Kodi area, this file and AddonInstaller.kt with the Kotlin compiler
//                                                       that ships with Gradle, then runs main() below; exit code 1 on a failure)
import io.github.bl00mingr0se.evlc.engine.AddonInstaller
import org.videolan.vlc.addons.kodi.KodiEngineZip
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private var failures = 0
private var checks = 0

private fun check(ok: Boolean, what: String) {
    checks++
    if (!ok) {
        failures++
        println("FAILED: $what")
    }
}

private fun zipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { z ->
        for ((name, bytes) in entries) {
            z.putNextEntry(ZipEntry(name))
            z.write(bytes)
            z.closeEntry()
        }
    }
    return out.toByteArray()
}

private fun zip(vararg entries: Pair<String, ByteArray>): InputStream = ByteArrayInputStream(zipBytes(*entries))

/** Java's writer refuses two entries with one name, so the second entry is written as "b.py" and renamed in the bytes (the same length) */
private fun zipWithTwoEntriesNamedAlike(first: Pair<String, ByteArray>): InputStream {
    val raw = zipBytes(first, "a.py" to text("1"), "b.py" to text("2"), END)
    val from = text("b.py")
    val to = text("a.py")
    var i = 0
    while (i <= raw.size - from.size) {
        if (raw.copyOfRange(i, i + from.size).contentEquals(from)) {
            to.copyInto(raw, i)
            i += from.size
        } else {
            i++
        }
    }
    return ByteArrayInputStream(raw)
}

private fun text(s: String) = s.toByteArray()
private val END = AddonInstaller.END_MARKER to ByteArray(0)

private fun tree(dir: File): Map<String, String> {
    val out = java.util.TreeMap<String, String>()
    fun walk(f: File) {
        for (c in f.listFiles() ?: return) if (c.isDirectory) walk(c) else out[c.relativeTo(dir).path] = c.readText()
    }
    walk(dir)
    return out
}

private fun writeAddon(dir: File, files: Map<String, String>) {
    for ((path, content) in files) {
        val f = File(dir, path)
        f.parentFile.mkdirs()
        f.writeText(content)
    }
}

fun main() {
    val tmp = Files.createTempDirectory("evlc-installer-check").toFile()
    try {
        run(tmp)
    } finally {
        tmp.deleteRecursively()
    }
    println("$checks checks, $failures failures")
    if (failures > 0) System.exit(1)
}

private fun run(tmp: File) {
    var n = 0
    fun fresh(limits: AddonInstaller.Limits = AddonInstaller.Limits()): Pair<File, AddonInstaller> {
        val root = File(tmp, "engine" + n++)
        root.mkdirs()
        return root to AddonInstaller(root, setOf("plugin.video.evlc.demo"), limits)
    }

    // 1. the real writer of the main app, then the installer: the same files come out
    val source = File(tmp, "source")
    writeAddon(source, mapOf("addon.xml" to "<addon id=\"plugin.video.t\"/>", "default.py" to "print('hi')\n", "resources/lib/a/b.py" to "x = 1\n", "resources/empty.txt" to ""))
    val packed = ByteArrayOutputStream()
    KodiEngineZip.write(source, packed)
    val (root1, installer1) = fresh()
    check(installer1.install("plugin.video.t", "1.0.0|5|99|", ByteArrayInputStream(packed.toByteArray())) == null, "a real archive installs")
    check(tree(File(root1, "addons/plugin.video.t")) == tree(source), "the files that come out are the files that went in")
    check(installer1.stamps() == mapOf("plugin.video.t" to "1.0.0|5|99|"), "the stamp is kept")
    check(File(root1, "staging").listFiles().orEmpty().isEmpty(), "no work folder is left")

    // 2. an update replaces the files (a file gone, a file new) and the stamp
    writeAddon(File(tmp, "source2"), mapOf("addon.xml" to "<addon id=\"plugin.video.t\" version=\"2\"/>", "new.py" to "n"))
    val packed2 = ByteArrayOutputStream()
    KodiEngineZip.write(File(tmp, "source2"), packed2)
    check(installer1.install("plugin.video.t", "2.0.0|6|50|", ByteArrayInputStream(packed2.toByteArray())) == null, "an update installs")
    check(tree(File(root1, "addons/plugin.video.t")) == tree(File(tmp, "source2")), "the old files are gone, the new ones are there")
    check(installer1.stamps() == mapOf("plugin.video.t" to "2.0.0|6|50|"), "the stamp is the new one")

    // 3. archives that must be refused, and the add-on stays as it was
    val good = tree(File(root1, "addons/plugin.video.t"))
    val a = "addon.xml" to text("<addon/>")
    val hostile = linkedMapOf(
        "a name that leaves the folder" to zip(a, "../evil.py" to text("x"), END),
        "an absolute name" to zip(a, "/etc/evil.py" to text("x"), END),
        "a backslash" to zip(a, "x\\y.py" to text("x"), END),
        "a hidden step up" to zip(a, "ok/../../evil.py" to text("x"), END),
        "a drive letter" to zip(a, "C:evil.py" to text("x"), END),
        "two entries with one name" to zipWithTwoEntriesNamedAlike(a),
        "no end marker" to zip(a, "b.py" to text("1")),
        "entries after the end marker" to zip(a, END, "late.py" to text("1")),
        "no addon.xml" to zip("default.py" to text("1"), END),
        "an empty archive" to zip(),
        "not a zip at all" to ByteArrayInputStream(text("this is not a zip archive")),
    )
    for ((what, archive) in hostile) {
        val problem = installer1.install("plugin.video.t", "9", archive)
        check(problem != null, "refused: $what")
        check(tree(File(root1, "addons/plugin.video.t")) == good, "the add-on is unchanged after: $what")
        check(!File(tmp, "evil.py").exists() && !File(root1, "evil.py").exists() && !File(root1, "addons/evil.py").exists(), "nothing was written outside after: $what")
        check(File(root1, "staging").listFiles().orEmpty().isEmpty(), "no work folder is left after: $what")
    }
    check(installer1.stamps() == mapOf("plugin.video.t" to "2.0.0|6|50|"), "a refused archive does not touch the stamp")

    // 4. an archive that is cut in the middle (the pipe closed): refused and nothing half installed
    val whole = ByteArrayOutputStream()
    KodiEngineZip.write(source, whole)
    val bytes = whole.toByteArray()
    // the cut that matters most: right before the end marker, when every file is there and only the marker is missing
    val markerAt = String(bytes, Charsets.ISO_8859_1).indexOf(AddonInstaller.END_MARKER) - 30
    check(markerAt > 0, "the marker is in the archive")
    for (cut in listOf(bytes.size / 3, bytes.size / 2, markerAt)) {
        val (rootCut, cutInstaller) = fresh()
        val problem = cutInstaller.install("plugin.video.t", "1", ByteArrayInputStream(bytes.copyOf(cut)))
        check(problem != null, "a cut archive ($cut of ${bytes.size} bytes) is refused")
        check(!File(rootCut, "addons/plugin.video.t").exists(), "a cut archive leaves no add-on ($cut)")
    }

    // 5. ids and stamps
    val (_, idInstaller) = fresh()
    val ok = { zip("addon.xml" to text("<addon/>"), END) }
    for (bad in listOf("", ".", "..", "../x", "a/b", ".hidden", "a b", "x".repeat(200), "plugin.video.evlc.demo")) {
        check(idInstaller.install(bad, "1", ok()) != null, "the id \"${bad.take(20)}\" is refused")
    }
    check(idInstaller.install("plugin.video.ok", "bad\nstamp", ok()) != null, "a stamp with a line break is refused")
    check(idInstaller.install("plugin.video.ok", "s".repeat(400), ok()) != null, "a long stamp is refused")
    check(idInstaller.install("script.module.ok-1_2", "1", ok()) == null, "a plain module id is fine")
    check(idInstaller.remove("plugin.video.evlc.demo") != null, "the demo add-on cannot be removed")
    check(idInstaller.remove("../x") != null, "a bad id cannot be removed")

    // 6. limits
    val (_, tight) = fresh(AddonInstaller.Limits(maxEntries = 3, maxFileBytes = 10, maxUnpackedBytes = 15))
    check(tight.install("plugin.video.l", "1", zip(a, "1.py" to text("1"), "2.py" to text("2"), "3.py" to text("3"), END)) != null, "too many files are refused")
    check(tight.install("plugin.video.l", "1", zip(a, "big.py" to ByteArray(11), END)) != null, "a file over the limit is refused")
    check(tight.install("plugin.video.l", "1", zip(a, "x.py" to ByteArray(8), "y.py" to ByteArray(8), END)) != null, "an archive over the total limit is refused")
    check(tight.install("plugin.video.l", "1", zip(a, "x.py" to ByteArray(5), END)) == null, "a small one is fine")

    // 7. remove and the list
    val (root7, inst7) = fresh()
    check(inst7.install("plugin.video.r", "s1", ok()) == null && inst7.install("script.module.r", "s2", ok()) == null, "two add-ons installed")
    File(root7, "userdata/plugin.video.r").mkdirs()
    File(root7, "userdata/plugin.video.r/settings.xml").writeText("<settings/>")
    check(inst7.stamps() == mapOf("plugin.video.r" to "s1", "script.module.r" to "s2"), "both are listed")
    check(inst7.remove("plugin.video.r") == null, "remove")
    check(!File(root7, "addons/plugin.video.r").exists() && !File(root7, "stamps/plugin.video.r").exists(), "files and stamp are gone")
    check(File(root7, "userdata/plugin.video.r/settings.xml").exists(), "the data of the add-on stays")
    check(inst7.stamps() == mapOf("script.module.r" to "s2"), "only the other one is listed")
    File(root7, "addons/script.module.r").deleteRecursively()
    check(inst7.stamps().isEmpty(), "a stamp without files is not listed")
    check(inst7.remove("plugin.video.never") == null, "removing what is not there is fine")

    // 8. a work folder left behind by a stopped install is cleaned at the next one
    val (root8, inst8) = fresh()
    File(root8, "staging/leftover.123/deep").mkdirs()
    File(root8, "staging/leftover.123/deep/f").writeText("x")
    check(inst8.install("plugin.video.c", "1", ok()) == null, "install after a stopped one")
    check(File(root8, "staging").listFiles().orEmpty().isEmpty(), "the leftover is gone")
}
