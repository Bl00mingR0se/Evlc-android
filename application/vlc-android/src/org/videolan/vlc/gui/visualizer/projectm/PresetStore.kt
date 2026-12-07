package org.videolan.vlc.gui.visualizer.projectm

import android.content.Context
import android.content.SharedPreferences
import org.videolan.vlc.gui.visualizer.VisualizerSettings
import java.io.File

/**
 * The Milkdrop presets that the user imported, and what is known about them.
 *
 * A preset is a program written by someone else (it has expressions that the engine runs for every frame), so the store
 * keeps three things apart from the files:
 *  - a copy of every preset in the private storage of the app (the file that was imported is never touched again),
 *    with a plain name: letters, digits and a few signs, so that no strange file name reaches the engine;
 *  - the names of the presets that the engine refused, or that were being shown when the app died ("skipped"): they
 *    are not loaded again until the user asks for them to be tried again;
 *  - the "pending" marker: the name of the preset that is being loaded or shown right now. It is written to the disk
 *    before the engine gets the preset and cleared when the screen is left in the normal way, so a marker that is still
 *    there when the screen opens means that the app died with that preset (see [takePending]).
 */
class PresetStore(context: Context, private val settings: SharedPreferences) {
    private val base = File(context.applicationContext.filesDir, "projectm")

    /** The presets, one ".milk" file each */
    val folder = File(base, "presets")

    /** The pictures that presets use (textures), where the engine looks for them */
    val textureFolder = File(base, "textures")

    /** Makes the folders, and removes what an import that was interrupted left behind */
    fun makeFolders() {
        folder.mkdirs()
        textureFolder.mkdirs()
        for (directory in arrayOf(folder, textureFolder)) {
            directory.listFiles()?.filter { it.isFile && it.name.endsWith(".tmp") }?.forEach { it.delete() }
        }
    }

    /** The file names of all imported presets, in alphabetical order */
    fun all(): List<String> {
        val files = folder.listFiles() ?: return emptyList()
        return files.filter { it.isFile && it.name.endsWith(".milk", ignoreCase = true) }
                .map { it.name }
                .sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    /** The presets that can be shown: the imported ones except the skipped ones */
    fun usable(): List<String> {
        val skipped = skippedNames()
        return all().filter { it !in skipped }
    }

    fun file(name: String): File = File(folder, name)

    /** The number of pictures of presets that are stored */
    fun pictureCount(): Int = textureFolder.list()?.size ?: 0

    /** The names of the presets that are not loaded (the engine refused them, or the app died while they were shown) */
    fun skippedNames(): Set<String> {
        // a copy: the set that the preferences hand out must never be changed
        return HashSet<String>(settings.getStringSet(VisualizerSettings.KEY_PRESET_BAD, null) ?: emptySet<String>())
    }

    fun skip(name: String) {
        val names = HashSet<String>(skippedNames())
        names.add(name)
        settings.edit().putStringSet(VisualizerSettings.KEY_PRESET_BAD, names).commit()
    }

    /** The skipped presets are tried again */
    fun forgetSkipped() {
        settings.edit().remove(VisualizerSettings.KEY_PRESET_BAD).commit()
    }

    /**
     * Writes (or clears, with null) the name of the preset that the engine is about to get. It is written with commit(),
     * so it is on the disk before the engine can bring the app down.
     */
    fun setPending(name: String?) {
        val edit = settings.edit()
        if (name == null) edit.remove(VisualizerSettings.KEY_PRESET_PENDING) else edit.putString(VisualizerSettings.KEY_PRESET_PENDING, name)
        edit.commit()
    }

    /**
     * The name of the preset that was pending when the app died (the marker is cleared), null when the last visit of
     * the visualizer ended in the normal way. The caller skips that preset.
     */
    fun takePending(): String? {
        val name = settings.getString(VisualizerSettings.KEY_PRESET_PENDING, null)
        if (name != null) setPending(null)
        return name
    }

    /** Deletes every imported preset and picture and forgets what was known about them. Returns the number of presets. */
    fun deleteAll(): Int {
        var count = 0
        folder.listFiles()?.forEach { if (it.isFile && it.delete() && it.name.endsWith(".milk", ignoreCase = true)) count++ }
        textureFolder.listFiles()?.forEach { if (it.isFile) it.delete() }
        settings.edit()
                .remove(VisualizerSettings.KEY_PRESET_BAD)
                .remove(VisualizerSettings.KEY_PRESET_PENDING)
                .remove(VisualizerSettings.KEY_PRESET)
                .commit()
        return count
    }
}
