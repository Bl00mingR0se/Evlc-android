/*
 * ************************************************************************
 *  AtmosAudioRouter.kt
 * *************************************************************************
 * E-VLC: keeps the way libvlc routes the audio in line with the output in use. It listens to the audio outputs
 * ([AtmosCapabilityDetector]: outputs plugged or unplugged, HDMI audio plug state, platform spatializer) and to the
 * settings (routing mode, audio output), asks [AtmosRoutingPolicy] what has to be done and hands the plan to the player.
 * Every re-evaluation is logged under the VLC/AtmosRouter tag.
 *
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
 */

package org.videolan.vlc.media

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.MainThread
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import org.videolan.resources.VLCOptions
import org.videolan.tools.KEY_AOUT
import org.videolan.tools.KEY_ATMOS_ROUTING_MODE
import org.videolan.tools.KEY_AUDIO_DIGITAL_OUTPUT

private const val TAG = "VLC/AtmosRouter"

/**
 * @param settings the settings of the app
 * @param applyPlan hands a plan to the player; returns false if libvlc did not accept it
 */
class AtmosAudioRouter(
        context: Context,
        private val settings: SharedPreferences,
        private val applyPlan: (AtmosRoutePlan) -> Boolean
) {
    private val detector = AtmosCapabilityDetector(context)
    private val currentPlan = MutableLiveData<AtmosRoutePlan>()

    /** How the audio is routed right now, for the player HUD */
    val route: LiveData<AtmosRoutePlan> get() = currentPlan

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            KEY_AUDIO_DIGITAL_OUTPUT -> onDigitalOutputSwitched()
            KEY_ATMOS_ROUTING_MODE, KEY_AOUT -> update("setting changed: $key")
            else -> Unit
        }
    }

    /** Is the sound sent out as compressed audio (digital output) right now? That is what the in-player switch shows. */
    val isDigitalOutputActive: Boolean
        get() = route.value?.let { it.digitalOutput || it.path == AtmosOutputPath.HDMI_PASSTHROUGH }
                ?: VLCOptions.isAudioDigitalOutputEnabled(settings)

    /** Starts to watch the settings and the audio outputs, and routes the audio for the output in use */
    @MainThread
    fun start() {
        settings.registerOnSharedPreferenceChangeListener(prefListener)
        detector.start { update("audio output changed") }
        update("started")
    }

    fun stop() {
        settings.unregisterOnSharedPreferenceChangeListener(prefListener)
        detector.stop()
    }

    /**
     * The in-player digital output switch (and the one of the TV interface) is an explicit choice:
     * it becomes the routing mode.
     */
    @MainThread
    fun setAudioDigitalOutputEnabled(enabled: Boolean): Boolean {
        val mode = if (enabled) AtmosRoutingMode.HDMI_PASSTHROUGH else AtmosRoutingMode.DISABLED
        settings.edit().putString(KEY_ATMOS_ROUTING_MODE, mode.prefValue).apply()
        return update("digital output switched ${if (enabled) "on" else "off"}")
    }

    /**
     * Works out how the audio has to be routed for the routing setting and the audio output in use, and applies it
     * to libvlc. It runs whenever the setting or the audio output changes: nothing has to be restarted.
     *
     * @param reason what made it run, for the log
     * @return false if libvlc did not accept the change
     */
    @MainThread
    fun update(reason: String = "requested"): Boolean {
        val mode = AtmosRoutingMode.fromPref(settings.getString(KEY_ATMOS_ROUTING_MODE, AtmosRoutingMode.AUTO.prefValue))
        // like libvlc, digital output is only there with the AudioTrack output (the default output counts)
        val digitalCapable = VLCOptions.getAout(settings)?.contains("audiotrack") ?: true
        val caps = detector.capabilities
        val plan = AtmosRoutingPolicy.plan(mode, caps, digitalCapable)
        val accepted = applyPlan(plan)
        if (currentPlan.value != plan) {
            val passthrough = plan.digitalOutput || plan.forcedDevice?.startsWith("encoded:") == true
            Log.i(TAG, "$reason: mode=${mode.prefValue} ${caps.describe()} -> ${plan.path}, device=${plan.forcedDevice ?: "follows the outputs"}, " +
                    "passthrough=${if (passthrough) "on" else "off"}, accepted=$accepted" +
                    if (plan.unavailable) " (the chosen mode is not available on this output)" else "")
            currentPlan.value = plan
        } else {
            Log.i(TAG, "$reason: the routing stays ${plan.path}")
        }
        return accepted
    }

    /** The "digital audio output" switch of the audio settings (and of the TV interface) is an explicit choice: it becomes the routing mode */
    private fun onDigitalOutputSwitched() {
        // the settings switch it off by themselves with OpenSL ES, that is not a choice
        if (VLCOptions.getAout(settings)?.contains("audiotrack") == false) return
        val mode = if (VLCOptions.isAudioDigitalOutputEnabled(settings)) AtmosRoutingMode.HDMI_PASSTHROUGH else AtmosRoutingMode.DISABLED
        // the change of the routing mode is picked up by the preference listener
        if (settings.getString(KEY_ATMOS_ROUTING_MODE, AtmosRoutingMode.AUTO.prefValue) != mode.prefValue) {
            settings.edit().putString(KEY_ATMOS_ROUTING_MODE, mode.prefValue).apply()
        }
    }
}
