package org.videolan.vlc.addons

import java.util.Locale

/** The two kinds of add-on package of E-VLC. Each one has its own reader, its own folder and its own list. */
enum class AddonRoute {
    /** The add-ons of E-VLC: a flat zip with a manifest.json, or a theme pack (AddonPackageReader and AddonManager) */
    STANDARD,

    /** Kodi add-ons: a .kodi archive, or a repository of GitHub (org.videolan.vlc.addons.kodi.KodiAddonHandler) */
    KODI
}

/**
 * Decides which handler gets a package, and nothing else. The decision is made by the NAME of the file only: a name that ends in
 * ".kodi" goes to the Kodi handler, any other name goes to the standard path, unchanged. The content is never looked at to
 * decide, and a package that the chosen handler refuses is refused: it is not passed on to the other handler (a Kodi archive
 * named .zip fails in the standard reader, a .kodi file that is not a Kodi add-on fails in the Kodi one).
 *
 * The import from GitHub is a feature of the Kodi side only, so it always goes there.
 */
object AddonRouter {
    const val KODI_EXTENSION = ".kodi"

    /** [displayName] is the name of the file as the picker shows it (null when it is not known: the standard path) */
    fun routeForName(displayName: String?): AddonRoute {
        val name = displayName?.trim()?.lowercase(Locale.ROOT) ?: return AddonRoute.STANDARD
        return if (name.length > KODI_EXTENSION.length && name.endsWith(KODI_EXTENSION)) AddonRoute.KODI else AddonRoute.STANDARD
    }

    fun routeForGitHub(): AddonRoute = AddonRoute.KODI

    /**
     * EVLC: .zip files for the Kodi button. Kodi's own downloads (the "all platforms" link of kodi.tv) are named .zip, so a file
     * picked with the button of the Kodi section may end in .zip as well as in .kodi. This changes nothing for the general button;
     * the content is checked by the Kodi reader either way, and a zip that is not a Kodi add-on is refused there.
     */
    fun isKodiPickerName(displayName: String?): Boolean {
        val name = displayName?.trim()?.lowercase(Locale.ROOT) ?: return false
        return (name.length > KODI_EXTENSION.length && name.endsWith(KODI_EXTENSION)) || (name.length > ZIP_EXTENSION.length && name.endsWith(ZIP_EXTENSION))
    }

    const val ZIP_EXTENSION = ".zip"
}
