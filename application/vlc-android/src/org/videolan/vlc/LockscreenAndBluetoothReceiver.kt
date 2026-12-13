/*
 * ************************************************************************
 *  LockscreenAndBluetoothReceiver.kt
 * *************************************************************************
 * E-VLC: the screen that wakes, and the connection of Bluetooth audio or of the car.
 *
 * Three settings, all off by default (then nothing changes):
 *
 *  - "lockscreen_keep_playing" (Settings > Video > Controls): a video that was playing when the screen went off, or when the
 *    player was left, comes back playing instead of waiting paused, and it is not paused either when the lock screen is showing
 *    at that moment. See [LockscreenRule]; the video player asks it in two places.
 *  - "block_bluetooth_autoplay" (Settings > Audio > Headset) and "block_car_autoplay" (Settings > Android Auto): a request to
 *    PLAY that reaches the media session within [AutoplayGuard.WINDOW_MS] after a Bluetooth audio device connected, or after the
 *    car (Android Auto) connected, is not taken. Many car stereos and headsets send "play" by themselves when they connect.
 *
 * What cannot be done, and is said in the settings: Android does not tell who sent a play request, so an autoplay of a connection
 * can only be told from a press of the person by the time (a real press in the first seconds has to be repeated), a play of a
 * track that was chosen (on the car screen, by voice) is never held back, and a connection that happens while E-VLC is not
 * running is only seen by the receiver below, which on Android 12 and later needs the Nearby devices permission.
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

package org.videolan.vlc

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.util.Log
import androidx.car.app.connection.CarConnection
import androidx.core.content.getSystemService
import org.videolan.tools.KEY_BLOCK_BLUETOOTH_AUTOPLAY
import org.videolan.tools.KEY_BLOCK_CAR_AUTOPLAY
import org.videolan.tools.KEY_LOCKSCREEN_KEEP_PLAYING
import org.videolan.tools.Settings
import org.videolan.tools.putSingle

private const val TAG = "VLC/Autoplay"

/**
 * Hears, even when E-VLC is not running, that a Bluetooth audio or hands-free profile connected, and notes the time (when the
 * setting "block_bluetooth_autoplay" is on). It does nothing else: it starts nothing and reads nothing from the device.
 * Android 8 and later still deliver these two broadcasts to the manifest (they are on the list of the exempted ones); Android 12
 * and later only deliver them to an app that holds the Nearby devices permission (BLUETOOTH_CONNECT).
 */
class LockscreenAndBluetoothReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED && action != BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED) return
        val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
        if (state != BluetoothProfile.STATE_CONNECTED) return
        AutoplayGuard.noteBluetoothConnection(context.applicationContext)
    }
}

/**
 * The rule that tells whether a request to play is the autoplay of a connection: the time of the last connection of each kind
 * is kept in the settings (so that a service that starts after the connection still knows it), and a request is held back
 * while the last connection is less than [WINDOW_MS] old and the setting for that kind is on.
 */
object AutoplayGuard {

    /** A request to play that comes sooner than this after a connection is taken for the autoplay of that connection */
    const val WINDOW_MS = 15_000L

    private const val KEY_LAST_BLUETOOTH = "autoplay_guard_last_bluetooth"
    private const val KEY_LAST_CAR = "autoplay_guard_last_car"

    /** [lastAt] is the time of a connection (0 when there was none) and it is at most [windowMs] before [now] */
    fun isRecent(lastAt: Long, now: Long, windowMs: Long = WINDOW_MS): Boolean {
        if (lastAt <= 0L) return false
        val age = now - lastAt
        return age >= 0L && age <= windowMs
    }

    /** The decision from its parts, so that it can be checked without a device */
    fun decide(bluetoothOn: Boolean, carOn: Boolean, lastBluetooth: Long, lastCar: Long, now: Long): Boolean {
        val bluetooth = bluetoothOn && isRecent(lastBluetooth, now)
        val car = carOn && isRecent(lastCar, now)
        return bluetooth || car
    }

    /** True when a request to play that comes now is the autoplay of a connection and has to be ignored */
    fun blocks(settings: SharedPreferences, now: Long = System.currentTimeMillis()): Boolean = decide(
        settings.getBoolean(KEY_BLOCK_BLUETOOTH_AUTOPLAY, false),
        settings.getBoolean(KEY_BLOCK_CAR_AUTOPLAY, false),
        settings.getLong(KEY_LAST_BLUETOOTH, 0L),
        settings.getLong(KEY_LAST_CAR, 0L),
        now)

    /**
     * The receiver is switched off in the manifest, so that a Bluetooth connection does not start E-VLC for nothing when the
     * setting is off, and it is switched on here while the setting is on. Called when the setting is changed and when the
     * playback service starts (which also repairs the state after a restore of the settings).
     */
    fun syncReceiver(context: Context) {
        try {
            val on = Settings.getInstance(context).getBoolean(KEY_BLOCK_BLUETOOTH_AUTOPLAY, false)
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, LockscreenAndBluetoothReceiver::class.java),
                if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP)
        } catch (e: Exception) {
            Log.w(TAG, "Could not set the state of the Bluetooth receiver", e)
        }
    }

    fun noteBluetoothConnection(context: Context) = note(context, KEY_BLOCK_BLUETOOTH_AUTOPLAY, KEY_LAST_BLUETOOTH)

    fun noteCarConnection(context: Context) = note(context, KEY_BLOCK_CAR_AUTOPLAY, KEY_LAST_CAR)

    private fun note(context: Context, switchKey: String, timeKey: String) {
        val settings = Settings.getInstance(context)
        if (!settings.getBoolean(switchKey, false)) return
        settings.putSingle(timeKey, System.currentTimeMillis())
        Log.i(TAG, "A connection came ($timeKey): requests to play of the next ${WINDOW_MS / 1000L} seconds are ignored")
    }

    /**
     * The type of the connection with the car changed from [before] (-1 when it was not known yet, which is the case when the
     * service has just started) to [now]. A projection that starts, or that is there when the service starts, is a connection.
     */
    fun carConnectionChanged(context: Context, before: Int, now: Int) {
        if (now == CarConnection.CONNECTION_TYPE_PROJECTION && before != CarConnection.CONNECTION_TYPE_PROJECTION) noteCarConnection(context)
    }

    /**
     * Watches the audio outputs of the phone for a Bluetooth one that is added while it is watched (the ones that were there
     * already are not new). It needs no permission, and works as long as the service lives. Returns what [OutputWatch.stop] needs,
     * or null when the outputs cannot be watched.
     */
    fun watchOutputs(context: Context): OutputWatch? {
        val audioManager = context.getSystemService<AudioManager>() ?: return null
        val known = HashSet<Int>()
        try {
            for (device in audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) known.add(device.id)
        } catch (e: Exception) {
            Log.w(TAG, "Could not list the audio outputs", e)
        }
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                var fresh = false
                if (addedDevices != null) {
                    for (device in addedDevices) {
                        // add() is false for an output that was there already
                        if (known.add(device.id) && device.isSink && isBluetooth(device.type)) fresh = true
                    }
                }
                if (fresh) noteBluetoothConnection(context)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (removedDevices != null) {
                    for (device in removedDevices) known.remove(device.id)
                }
            }
        }
        return try {
            audioManager.registerAudioDeviceCallback(callback, null)
            OutputWatch(audioManager, callback)
        } catch (e: Exception) {
            Log.w(TAG, "Could not watch the audio outputs", e)
            null
        }
    }

    /** What is needed to stop watching the audio outputs */
    class OutputWatch internal constructor(private val audioManager: AudioManager, private val callback: AudioDeviceCallback) {
        fun stop() {
            try {
                audioManager.unregisterAudioDeviceCallback(callback)
            } catch (e: Exception) {
                Log.w(TAG, "Could not stop watching the audio outputs", e)
            }
        }
    }

    private fun isBluetooth(type: Int): Boolean = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            || type == AudioDeviceInfo.TYPE_BLE_HEADSET
            || type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            || type == AudioDeviceInfo.TYPE_BLE_BROADCAST
            || type == AudioDeviceInfo.TYPE_HEARING_AID
}

/**
 * The rule of the video player when the screen wakes: with the setting "lockscreen_keep_playing" on, a video that was playing
 * comes back playing, and a lock screen that shows at that moment does not pause it.
 */
object LockscreenRule {

    /** Whether the person asked for the video to go on playing when the screen wakes (off by default, as before) */
    fun keepsPlaying(settings: SharedPreferences): Boolean = settings.getBoolean(KEY_LOCKSCREEN_KEEP_PLAYING, false)

    /**
     * The video comes back paused when it was not playing, or when the screen was off at the moment the player was left (the
     * setting turns that second reason off).
     */
    fun comesBackPaused(wasPlaying: Boolean, screenWasOff: Boolean, keepsPlaying: Boolean): Boolean =
        !wasPlaying || (screenWasOff && !keepsPlaying)

    /** The lock screen that shows when the video comes back pauses it, unless the setting says to keep playing */
    fun lockScreenPauses(lockScreenShows: Boolean, keepsPlaying: Boolean): Boolean = lockScreenShows && !keepsPlaying
}
