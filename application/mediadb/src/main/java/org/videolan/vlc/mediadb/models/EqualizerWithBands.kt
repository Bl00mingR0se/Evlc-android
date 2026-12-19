/*
 * ************************************************************************
 *  EqualizerWithBands.kt
 * *************************************************************************
 * Copyright © 2024 VLC authors and VideoLAN
 * Author: Nicolas POMEPUY
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 * **************************************************************************
 *
 *
 */

package org.videolan.vlc.mediadb.models

import androidx.room.Embedded
import androidx.room.Relation

data class EqualizerWithBands(
    @Embedded val equalizerEntry: EqualizerEntry,
    @Relation(
          parentColumn = "id",
          entityColumn = "equalizer_entry"
    )
    val bands: List<EqualizerBand>
) {
    /**
     * The 15 gains of the E-VLC bands, in dB. An equalizer that was saved with the 10 bands of libvlc is converted here (see
     * [EqBands.fromLegacy]): the database is not migrated, it holds 15 bands from the moment that an equalizer is saved again.
     */
    fun gains15(): FloatArray {
        val sorted = bands.sortedBy { it.index }
        val values = FloatArray(sorted.size) { sorted[it].bandValue }
        return if (values.size == EqBands.COUNT) FloatArray(EqBands.COUNT) { EqBands.clampDb(values[it]) } else EqBands.fromLegacy(values)
    }

    /** The preamp in dB, 0 for "no change" (the saved preamp is the one of libvlc, see [EqBands.LIBVLC_NEUTRAL_PREAMP]) */
    fun preampDb(): Float = EqBands.fromLegacyPreamp(equalizerEntry.preamp)

    /** What the equalizer engines are given */
    fun toEqState() = EqState(preampDb(), gains15())

    /** The same equalizer with its 15 bands, what the screens work with */
    fun normalized(): EqualizerWithBands =
        if (bands.size == EqBands.COUNT) this else copy(bands = gains15().mapIndexed { index, gain -> EqualizerBand(index, gain) })
}