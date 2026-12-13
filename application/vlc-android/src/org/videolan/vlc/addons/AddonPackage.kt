package org.videolan.vlc.addons

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/** An add-on as it comes out of a file: the manifest and every file of it, nothing is written anywhere yet */
class AddonPackage(val manifest: AddonManifest, val files: Map<String, ByteArray>)

sealed class PackageResult {
    class Ok(val pkg: AddonPackage) : PackageResult()
    class Invalid(val reason: String) : PackageResult()
}

/**
 * Reads the file that the user picked in More > Add-ons. It is either a zip (the .evlcaddon or .zip of an add-on: manifest.json
 * and its files at the top level of the zip) or, for a theme pack, one .json file that holds the manifest and the "colors".
 *
 * The file is not trusted, so the reader keeps to hard limits: [MAX_PACKAGE_BYTES] for the file, [MAX_FILES] files in it,
 * [MAX_FILE_BYTES] for one file after unpacking and [MAX_UNPACKED_BYTES] for all of them. File names must be plain names (no
 * folders, no "..", no hidden files) with the ending .js, .json, .txt or .md, so nothing can be written outside the folder of the
 * add-on and nothing that the system could run is accepted.
 */
object AddonPackageReader {
    const val MAX_PACKAGE_BYTES = 3 * 1024 * 1024
    const val MAX_FILE_BYTES = 1024 * 1024
    const val MAX_UNPACKED_BYTES = 4 * 1024 * 1024
    const val MAX_FILES = 24
    const val MANIFEST = "manifest.json"

    /** Files that the app keeps for every add-on itself: a package cannot bring its own */
    val RESERVED = setOf("state.json", "storage.json")

    fun read(bytes: ByteArray): PackageResult {
        if (bytes.isEmpty()) return PackageResult.Invalid("the file is empty")
        if (bytes.size > MAX_PACKAGE_BYTES) return PackageResult.Invalid("the file is bigger than ${MAX_PACKAGE_BYTES / (1024 * 1024)} MB")
        val isZip = bytes.size > 4 && bytes[0].toInt() == 0x50 && bytes[1].toInt() == 0x4B
        val files = if (isZip) {
            when (val unpacked = unzip(bytes)) {
                is Unpacked.Ok -> unpacked.files
                is Unpacked.Invalid -> return PackageResult.Invalid(unpacked.reason)
            }
        } else {
            // One .json file: the manifest of a theme pack that holds its colours itself
            val single = LinkedHashMap<String, ByteArray>()
            single[MANIFEST] = bytes
            single["theme.json"] = bytes
            single
        }
        return validate(files, !isZip)
    }

    private fun validate(files: Map<String, ByteArray>, single: Boolean): PackageResult {
        val manifestBytes = files[MANIFEST] ?: return PackageResult.Invalid("there is no $MANIFEST at the top of the package")
        val manifestText = String(manifestBytes, Charsets.UTF_8)
        val manifest = when (val parsed = AddonRules.parseManifest(manifestText)) {
            is ManifestResult.Ok -> parsed.manifest
            is ManifestResult.Invalid -> return PackageResult.Invalid(parsed.reason)
        }
        if (single && manifest.type != AddonType.THEME) return PackageResult.Invalid("a single .json file can only be a theme pack")
        val main = files[manifest.main] ?: return PackageResult.Invalid("the main file ${manifest.main} is not in the package")
        if (manifest.type == AddonType.THEME && AddonThemeResolver.parseTheme(String(main, Charsets.UTF_8)) == null) {
            return PackageResult.Invalid("the theme has no valid \"colors\" (names: ${AddonThemeResolver.KEYS.joinToString(", ")}; written as #RRGGBB)")
        }
        return PackageResult.Ok(AddonPackage(manifest, files))
    }

    private sealed class Unpacked {
        class Ok(val files: Map<String, ByteArray>) : Unpacked()
        class Invalid(val reason: String) : Unpacked()
    }

    private fun unzip(bytes: ByteArray): Unpacked {
        val files = LinkedHashMap<String, ByteArray>()
        var total = 0
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                val buffer = ByteArray(8192)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name
                    // What a Mac adds to a zip on its own is not part of the add-on
                    if (name.startsWith("__MACOSX/") || name.endsWith(".DS_Store")) continue
                    if (!AddonRules.isSafeFileName(name) || !AddonRules.isAllowedExtension(name)) {
                        return Unpacked.Invalid("the file name \"${name.take(40)}\" is not allowed (plain names at the top level of the zip, ending in .js, .json, .txt or .md)")
                    }
                    if (name in RESERVED) return Unpacked.Invalid("the file name $name is kept for the app")
                    if (files.size >= MAX_FILES) return Unpacked.Invalid("more than $MAX_FILES files")
                    if (files.containsKey(name)) return Unpacked.Invalid("the file $name is in the package twice")
                    val out = ByteArrayOutputStream()
                    var size = 0
                    while (true) {
                        val n = zip.read(buffer)
                        if (n < 0) break
                        size += n
                        total += n
                        if (size > MAX_FILE_BYTES) return Unpacked.Invalid("the file $name is bigger than ${MAX_FILE_BYTES / 1024} KB")
                        if (total > MAX_UNPACKED_BYTES) return Unpacked.Invalid("the package is bigger than ${MAX_UNPACKED_BYTES / (1024 * 1024)} MB when unpacked")
                        out.write(buffer, 0, n)
                    }
                    files[name] = out.toByteArray()
                }
            }
        } catch (e: ZipException) {
            return Unpacked.Invalid("the zip file is damaged")
        } catch (e: IOException) {
            return Unpacked.Invalid("the zip file could not be read")
        }
        if (files.isEmpty()) return Unpacked.Invalid("the zip file has no files")
        return Unpacked.Ok(files)
    }
}
