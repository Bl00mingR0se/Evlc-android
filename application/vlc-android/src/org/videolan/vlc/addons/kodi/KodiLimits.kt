package org.videolan.vlc.addons.kodi

/**
 * The limits of one import, as numbers that a caller can hand over. The defaults are the real ones ([KodiRules]); the unit tests
 * use small ones so that they do not have to write a gigabyte to see what happens at the limit.
 */
data class KodiLimits(
    /** The archive that is copied into the staging area and read */
    val maxArchiveBytes: Long = KodiRules.MAX_ARCHIVE_BYTES,
    val maxEntries: Int = KodiRules.MAX_ENTRIES,
    val maxFileBytes: Long = KodiRules.MAX_FILE_BYTES,
    /** Everything of one archive, once unpacked */
    val maxUnpackedBytes: Long = KodiRules.MAX_UNPACKED_BYTES,
    val maxAddons: Int = KodiRules.MAX_ADDONS_PER_ARCHIVE,
    /** An import is refused when it would leave less than this free */
    val freeSpaceReserveBytes: Long = KodiRules.FREE_SPACE_RESERVE_BYTES,
    /** While files are written the import stops when the free space falls below this */
    val freeSpaceFloorBytes: Long = KodiRules.FREE_SPACE_FLOOR_BYTES,
    /** The free space is looked at again after this many bytes were written */
    val freeSpaceCheckEveryBytes: Long = KodiRules.FREE_SPACE_CHECK_EVERY_BYTES,
    /** From this many unpacked bytes on an archive that unpacks to more than [maxRatio] times its own size is taken for a zip bomb */
    val ratioFromBytes: Long = KodiRules.RATIO_CHECK_FROM_BYTES,
    val maxRatio: Long = KodiRules.MAX_RATIO
) {
    companion object {
        val DEFAULT = KodiLimits()
    }
}
