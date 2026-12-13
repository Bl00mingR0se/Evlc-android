package org.videolan.vlc.addons

import android.content.Context
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import org.videolan.tools.Settings
import java.io.File
import java.io.IOException
import java.util.Locale

private const val TAG = "VLC/AddonManager"

/** An add-on that is installed: its manifest, its folder and whether the user turned it on */
class InstalledAddon(val manifest: AddonManifest, val dir: File, val enabled: Boolean) {
    val id: String get() = manifest.id
}

sealed class InstallResult {
    class Ok(val addon: InstalledAddon, val replaced: Boolean) : InstallResult()
    class Failed(val reason: String) : InstallResult()
}

/**
 * The add-ons of More > Add-ons: where they are kept, installing, removing and turning them on and off.
 *
 * Every add-on has its own folder in the private files of the app (files/addons/<id>/): the files of the package, a
 * state.json that holds the on/off switch and a storage.json that is the add-on's own store (evlc.storage). Nothing outside the
 * app can read or change these files. What an add-on may do (its permissions and hosts) is what its manifest says, and the
 * user accepted that list when installing it: an update that comes with a different list has to be accepted again, because
 * installing always asks.
 */
object AddonManager {
    private const val DIR = "addons"
    private const val STATE = "state.json"
    const val STORAGE = "storage.json"
    private val lock = Any()

    fun root(context: Context) = File(context.applicationContext.filesDir, DIR)

    /** Every installed add-on, by name. A folder that holds no valid manifest is left out. */
    fun list(context: Context): List<InstalledAddon> {
        val dirs = root(context).listFiles { f -> f.isDirectory && AddonRules.isValidId(f.name) } ?: return emptyList()
        return dirs.mapNotNull { load(it) }.sortedBy { it.manifest.name.lowercase(Locale.ENGLISH) }
    }

    fun get(context: Context, id: String): InstalledAddon? {
        if (!AddonRules.isValidId(id)) return null
        return load(File(root(context), id))
    }

    private fun load(dir: File): InstalledAddon? {
        val manifestFile = File(dir, AddonPackageReader.MANIFEST)
        if (!manifestFile.isFile || manifestFile.length() > AddonPackageReader.MAX_FILE_BYTES) return null
        return try {
            val parsed = AddonRules.parseManifest(manifestFile.readText(Charsets.UTF_8))
            if (parsed !is ManifestResult.Ok || parsed.manifest.id != dir.name) null
            else InstalledAddon(parsed.manifest, dir, readEnabled(dir))
        } catch (e: IOException) {
            Log.w(TAG, "Could not read the manifest in ${dir.name}", e)
            null
        }
    }

    private fun readEnabled(dir: File): Boolean = try {
        val file = File(dir, STATE)
        if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)).optBoolean("enabled", true) else true
    } catch (e: JSONException) {
        true
    } catch (e: IOException) {
        true
    }

    private fun writeState(dir: File, enabled: Boolean): Boolean = try {
        File(dir, STATE).writeText(JSONObject().put("enabled", enabled).toString(), Charsets.UTF_8)
        true
    } catch (e: IOException) {
        false
    }

    /**
     * Writes the package to the folder of its id. A package with an id that is installed already replaces that add-on, and
     * keeps what it stored and whether it is turned on. A new add-on starts turned on. The files are written to a folder next
     * to the final one and moved into place, so a failure half way leaves the old add-on as it was.
     */
    fun install(context: Context, pkg: AddonPackage): InstallResult = synchronized(lock) {
        val root = root(context)
        if (!root.isDirectory && !root.mkdirs()) return@synchronized InstallResult.Failed("the folder for add-ons could not be made")
        val id = pkg.manifest.id
        if (!AddonRules.isValidId(id)) return@synchronized InstallResult.Failed("the id is not valid")
        val finalDir = File(root, id)
        val tmp = File(root, ".tmp-$id")
        try {
            tmp.deleteRecursively()
            if (!tmp.mkdirs()) return@synchronized InstallResult.Failed("the folder for the add-on could not be made")
            for ((name, bytes) in pkg.files) {
                if (!AddonRules.isSafeFileName(name) || name in AddonPackageReader.RESERVED) {
                    tmp.deleteRecursively()
                    return@synchronized InstallResult.Failed("the file name $name is not allowed")
                }
                File(tmp, name).writeBytes(bytes)
            }
            val replaced = finalDir.isDirectory
            var enabled = true
            if (replaced) {
                enabled = readEnabled(finalDir)
                val stored = File(finalDir, STORAGE)
                if (stored.isFile) stored.copyTo(File(tmp, STORAGE), overwrite = true)
            }
            if (!writeState(tmp, enabled)) {
                tmp.deleteRecursively()
                return@synchronized InstallResult.Failed("the files could not be written")
            }
            // The old version is moved aside first and only deleted when the new one is in place
            val backup = File(root, ".old-$id")
            backup.deleteRecursively()
            if (replaced && !finalDir.renameTo(backup)) {
                tmp.deleteRecursively()
                return@synchronized InstallResult.Failed("the old version could not be moved aside")
            }
            if (!tmp.renameTo(finalDir)) {
                if (replaced) backup.renameTo(finalDir)
                tmp.deleteRecursively()
                return@synchronized InstallResult.Failed("the add-on could not be moved into place")
            }
            backup.deleteRecursively()
            val installed = load(finalDir) ?: return@synchronized InstallResult.Failed("the add-on could not be read after installing")
            InstallResult.Ok(installed, replaced)
        } catch (e: IOException) {
            Log.w(TAG, "Could not install $id", e)
            tmp.deleteRecursively()
            InstallResult.Failed("the files could not be written (${e.javaClass.simpleName})")
        }
    }

    /** Removes the add-on with everything it stored. A theme pack that was in use is no longer in use. */
    fun remove(context: Context, id: String): Boolean {
        if (!AddonRules.isValidId(id)) return false
        if (AddonSettings.activeThemeId(context) == id) AddonSettings.setActiveTheme(context, null)
        return synchronized(lock) { File(root(context), id).deleteRecursively() }
    }

    fun setEnabled(context: Context, id: String, enabled: Boolean): Boolean {
        val addon = get(context, id) ?: return false
        if (!enabled && AddonSettings.activeThemeId(context) == id) AddonSettings.setActiveTheme(context, null)
        return synchronized(lock) { writeState(addon.dir, enabled) }
    }

    /** The source of the script of [addon] (null when it is not a script or the file cannot be read) */
    fun readScript(addon: InstalledAddon): String? {
        if (addon.manifest.type != AddonType.SCRIPT) return null
        return readMain(addon)
    }

    fun readTheme(addon: InstalledAddon): AddonTheme? {
        if (addon.manifest.type != AddonType.THEME) return null
        return AddonThemeResolver.parseTheme(readMain(addon) ?: return null)
    }

    private fun readMain(addon: InstalledAddon): String? {
        val file = File(addon.dir, addon.manifest.main)
        if (!file.isFile || file.length() > AddonPackageReader.MAX_FILE_BYTES) return null
        return try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            Log.w(TAG, "Could not read ${addon.manifest.main} of ${addon.id}", e)
            null
        }
    }

    fun storageOf(addon: InstalledAddon) = AddonStorage(File(addon.dir, STORAGE))

    /** The theme pack that is chosen, null when none is chosen or the pack is gone or turned off */
    fun activeTheme(context: Context): AddonTheme? {
        val id = AddonSettings.activeThemeId(context) ?: return null
        val addon = get(context, id) ?: return null
        if (!addon.enabled) return null
        return readTheme(addon)
    }
}

/** What the add-on screens remember in the settings of the app */
object AddonSettings {
    private const val KEY_THEME = "evlc_addon_theme"

    fun activeThemeId(context: Context): String? = Settings.getInstance(context).getString(KEY_THEME, null)

    fun setActiveTheme(context: Context, id: String?) {
        val prefs = Settings.getInstance(context)
        if (id == null) prefs.edit().remove(KEY_THEME).apply() else prefs.edit().putString(KEY_THEME, id).apply()
    }
}
