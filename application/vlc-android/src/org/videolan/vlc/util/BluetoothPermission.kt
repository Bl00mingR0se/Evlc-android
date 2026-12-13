package org.videolan.vlc.util

import android.Manifest
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.content.getSystemService
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import org.videolan.resources.AndroidDevices
import org.videolan.tools.KEY_TV_ONBOARDING_DONE
import org.videolan.tools.Settings
import org.videolan.tools.putSingle
import org.videolan.vlc.gui.onboarding.ONBOARDING_DONE_KEY

/**
 * The Nearby devices permission (BLUETOOTH_CONNECT, Android 12+) only tells the app whether a Bluetooth headset is connected.
 * It is not asked during the onboarding: it is asked once, when Bluetooth headphones or earbuds are really connected as an
 * audio output while the app is on screen. A refusal is final until the user changes it in the settings of the system.
 */
object BluetoothPermission {

    private const val TAG = "VLC/BluetoothPermission"
    const val REQUEST_CODE = 4242
    private const val KEY_ASKED = "bluetooth_permission_asked"

    /** Asks for the permission when a Bluetooth audio output is connected while [activity] is on screen */
    fun watch(activity: FragmentActivity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val audioManager = activity.getSystemService<AudioManager>() ?: return
        // Told about the outputs that are connected when it is registered, then about each one that comes
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                if (addedDevices?.any { it.isSink && isBluetooth(it.type) } == true) askIfNeeded(activity)
            }
        }
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                try {
                    audioManager.registerAudioDeviceCallback(callback, null)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not watch the audio outputs", e)
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                try {
                    audioManager.unregisterAudioDeviceCallback(callback)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not stop watching the audio outputs", e)
                }
            }
        })
    }

    /**
     * Asks for the permission now: the person has just switched on a setting that needs it (a Bluetooth connection is only seen
     * while E-VLC is not running with it). Nothing is asked below Android 12, when it is granted already, or when the screen closes.
     */
    fun askNow(activity: FragmentActivity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || activity.isFinishing || Permissions.canCheckBluetoothDevices(activity)) return
        ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQUEST_CODE)
    }

    private fun isBluetooth(type: Int) = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            || type == AudioDeviceInfo.TYPE_BLE_HEADSET
            || type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            || type == AudioDeviceInfo.TYPE_BLE_BROADCAST
            || type == AudioDeviceInfo.TYPE_HEARING_AID

    private fun askIfNeeded(activity: FragmentActivity) {
        if (activity.isFinishing || Permissions.canCheckBluetoothDevices(activity)) return
        val settings = Settings.getInstance(activity)
        val onboardingDone = if (AndroidDevices.isTv) settings.getBoolean(KEY_TV_ONBOARDING_DONE, false)
        else settings.getBoolean(ONBOARDING_DONE_KEY, false)
        if (!onboardingDone || settings.getBoolean(KEY_ASKED, false)) return
        settings.putSingle(KEY_ASKED, true)
        Log.i(TAG, "A Bluetooth audio output is connected: asking for the Nearby devices permission")
        ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQUEST_CODE)
    }
}
