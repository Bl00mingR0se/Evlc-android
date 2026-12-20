package org.videolan.vlc.addons.kodi

import java.io.File

/** What the settings.xml of an add-on holds, as numbers for the Details screen */
sealed class KodiSettingsInfo {
    /** The add-on has no settings.xml */
    object None : KodiSettingsInfo()

    /** The file is in the old format of Kodi 17 and before, which E-VLC does not read yet */
    object Legacy : KodiSettingsInfo()

    /** [skipped] settings were left out because they were not usable */
    class Present(val settings: Int, val categories: Int, val groups: Int, val skipped: Int) : KodiSettingsInfo()

    class Invalid(val reason: String) : KodiSettingsInfo()
}

/** The languages of an add-on: the codes that it has files for ("en_gb", "it_it"), the one that is shown, and how many texts that gives */
class KodiLanguageInfo(val available: List<String>, val used: String?, val texts: Int)

/**
 * What the Details screen of a Kodi add-on shows, worked out from its files: nothing of the add-on is run, and nothing is changed.
 * [files] is what the add-on's own folder holds, [data] what it keeps for itself in its private data folder (settings included).
 * A count whose walk had to stop early says so ([KodiStorage.Usage.complete]).
 */
class KodiDetails(
    val languages: KodiLanguageInfo,
    val settings: KodiSettingsInfo,
    /** How many settings have a value that the user saved (all the others are at their defaults) */
    val saved: Int,
    val theme: KodiTheme,
    val files: KodiStorage.Usage,
    val data: KodiStorage.Usage,
    /** True when the data folder holds the file of the saved settings */
    val hasSettingsFile: Boolean,
    /** True when it holds the copy of a damaged settings file that was kept */
    val hasDamagedCopy: Boolean
) {
    /** True when "Clear saved data" would delete something: anything in the data folder besides the settings file (a count that stopped early may hide more) */
    val canClear: Boolean get() = !data.complete || data.files + data.folders > (if (hasSettingsFile) 1 else 0)

    /** True when "Reset settings" would delete something: the file of the saved settings, or the copy of a damaged one */
    val canReset: Boolean get() = hasSettingsFile || hasDamagedCopy

    companion object {
        /**
         * The details of the add-on in [addonDir] with its private folder [dataDir], with its texts in [language] ("it_it", or null for
         * English). The two long walks (the skin files and the folders) ask [cancelled] as they go; the result is null when it says yes.
         */
        fun read(addonDir: File, dataDir: File, language: String?, cancelled: () -> Boolean = { false }): KodiDetails? {
            val codes = KodiStrings.codes(addonDir)
            val table = KodiStrings.load(addonDir, language)
            val settings = when (val result = KodiSettingsParser.load(addonDir)) {
                is KodiSettingsResult.Ok -> KodiSettingsInfo.Present(
                    result.schema.settings.size,
                    result.schema.categories.size,
                    result.schema.categories.sumOf { it.groups.size },
                    result.schema.skipped
                )
                KodiSettingsResult.None -> KodiSettingsInfo.None
                KodiSettingsResult.Legacy -> KodiSettingsInfo.Legacy
                is KodiSettingsResult.Invalid -> KodiSettingsInfo.Invalid(result.reason)
            }
            val settingsFile = File(dataDir, KodiSettingsStore.FILE_NAME)
            val saved = KodiSettingsStore(settingsFile).load().values.size
            val theme = KodiThemeParser.read(addonDir, cancelled)
            val files = KodiStorage.measure(addonDir, cancelled)
            val data = KodiStorage.measure(dataDir, cancelled)
            if (cancelled()) return null
            val damaged = File(dataDir, KodiSettingsStore.FILE_NAME + KodiSettingsStore.DAMAGED_SUFFIX)
            return KodiDetails(
                KodiLanguageInfo(codes, table.language, table.size), settings, saved, theme, files, data,
                settingsFile.exists(), damaged.exists()
            )
        }

        /** Deletes everything that the add-on saved in [dataDir] except its settings. True when all of it is gone. */
        fun clearSaved(dataDir: File): Boolean = KodiStorage.clear(dataDir, setOf(KodiSettingsStore.FILE_NAME))

        /** Sets every setting back to its default: the file of the saved values goes, and the damaged one that may be kept next to it. True when both are gone. */
        fun resetSettings(dataDir: File): Boolean = resetSettings(dataDir) { KodiStorage.deleteTree(it) }

        /** [delete] removes one file or folder and tells whether it is gone (it is called for both, even when the first could not be removed) */
        internal fun resetSettings(dataDir: File, delete: (File) -> Boolean): Boolean {
            val first = delete(File(dataDir, KodiSettingsStore.FILE_NAME))
            val second = delete(File(dataDir, KodiSettingsStore.FILE_NAME + KodiSettingsStore.DAMAGED_SUFFIX))
            return first && second
        }
    }
}
