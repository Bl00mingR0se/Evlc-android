package io.github.bl00mingr0se.evlc.engine

import android.content.Context
import java.io.File

/**
 * EVLC: add-on engine. Where the files of the add-ons live: in the folder of this app only (filesDir/kodi/addons/<id>, the data of an
 * add-on in filesDir/kodi/userdata/<id>). EVLC cannot see this folder and the add-ons cannot see EVLC's. The Python side
 * (evlc_kodi.engine) makes the paths itself from the id of the add-on; EVLC never names a path.
 */
object AddonFiles {
    const val DEMO_ID = "plugin.video.evlc.demo"

    fun root(context: Context): File = File(context.filesDir, "kodi")

    fun root(context: Context): File = File(context.filesDir, "kodi")

    fun addonsDir(context: Context): File = File(root(context), "addons").canonicalFile
    fun userdataDir(context: Context): File = File(root(context), "userdata").canonicalFile

    /** Ensures any path (id or <library>) stays strictly inside parent. */
    fun resolveJailed(parent: File, relativePath: String): File? {
        if (relativePath.isBlank()) return null
        val parentCanon = parent.canonicalFile
        val candidate = File(parentCanon, relativePath).canonicalFile
        val prefix = parentCanon.path.trimEnd(File.separatorChar) + File.separatorChar
        return if (candidate.path == parentCanon.path || candidate.path.startsWith(prefix)) {
            candidate
        } else {
            null
        }
    }

    fun addonDir(context: Context, addonId: String): File? =
        resolveJailed(addonsDir(context), addonId)

    fun addonDataDir(context: Context, addonId: String): File? =
        resolveJailed(userdataDir(context), addonId)

    /** The demo add-on of the engine tests is part of this app (assets/demo-addon): ... */

    /** The demo add-on of the engine tests is part of this app (assets/demo-addon): it is copied to the add-on folder (a few KB). */
    fun installDemo(context: Context) {
        copyAssets(context, "demo-addon/$DEMO_ID", File(root(context), "addons/$DEMO_ID"))
    }

    private fun copyAssets(context: Context, from: String, to: File) {
        val names = context.assets.list(from)
        if (names == null || names.isEmpty()) {
            // a file
            to.parentFile?.mkdirs()
            context.assets.open(from).use { input -> to.outputStream().use { out -> input.copyTo(out) } }
        } else {
            to.mkdirs()
            for (n in names) copyAssets(context, "$from/$n", File(to, n))
        }
    }
}
