package org.videolan.vlc
/*
 * ************************************************************************
 *  VlcTrack.kt
 * *************************************************************************
 * Copyright © 2022 VLC authors and VideoLAN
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
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.vlc.gui.dialogs.adapters.VlcTrack

/** What FFmpeg calls AV_PROFILE_EAC3_DDP_ATMOS and AV_PROFILE_TRUEHD_ATMOS: libvlc hands it over as the track profile */
private const val PROFILE_ATMOS = 30
private val ATMOS_TEXT = Regex("(?<![a-z])(atmos|joc)(?![a-z])")
private val DOLBY_CODECS = setOf("eac3", "ec-3", "trhd", "truehd", "mlp")

/**
 * Tracks do not say that they carry Atmos in a standard way: libvlc gives the FFmpeg profile of E-AC-3 / TrueHD
 * tracks, and files often name their tracks "Dolby Atmos".
 */
private fun isAtmosTrack(track: IMedia.Track): Boolean {
    if (track.type != IMedia.Track.Type.Audio) return false
    val codec = track.codec?.trim()?.lowercase().orEmpty()
    if (codec in DOLBY_CODECS && track.profile == PROFILE_ATMOS) return true
    val text = listOfNotNull(track.name, track.description, track.codec, track.originalCodec).joinToString(" ").lowercase()
    return ATMOS_TEXT.containsMatchIn(text)
}

class VlcTrackImpl : VlcTrack {
    lateinit var mediaTrack: IMedia.Track

    constructor(track: IMedia.Track) {
        this.mediaTrack = track
    }

    override fun getId() = mediaTrack.id

    override fun getName() = mediaTrack.name
    override fun getWidth() = (mediaTrack as? IMedia.VideoTrack)?.width ?: 0
    override fun getHeight() = (mediaTrack as? IMedia.VideoTrack)?.height ?: 0
    override fun getProjection() = (mediaTrack as? IMedia.VideoTrack)?.projection ?: 0 //todo good default value?
    override fun getFrameRateDen() = (mediaTrack as? IMedia.VideoTrack)?.frameRateDen ?: 0 //todo good default value?
    override fun getFrameRateNum() = (mediaTrack as? IMedia.VideoTrack)?.frameRateNum ?: 0 //todo good default value?
    override fun isAtmos() = isAtmosTrack(mediaTrack)
    override fun getCodecName(): String? = mediaTrack.codec

}