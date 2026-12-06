package org.videolan.vlc.gui.onboarding

import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.ViewModel
import org.videolan.resources.AndroidDevices

class OnboardingViewModel : ViewModel() {
    var permissionAlreadyAsked: Boolean = false
    var notificationPermissionAlreadyAsked: Boolean = false
    var scanStorages = true
    var permissionType: PermissionType = PermissionType.ALL

    /** Where the permission sequence of the permission screen stands, see [PermissionStep] */
    var permissionStep = PermissionStep.NONE

    var theme = if (AndroidDevices.canUseSystemNightMode()) AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM else AppCompatDelegate.MODE_NIGHT_AUTO
    var currentFragment = FragmentName.WELCOME
}

enum class PermissionType {
    NONE, MEDIA, ALL
}

/**
 * The permissions of the permission screen are asked one after the other:
 * first the access to all the files (a page of the system settings), then the media permissions
 * (Photos and videos, Music and audio). Nearby devices (Bluetooth) is not part of it.
 */
enum class PermissionStep {
    /** nothing was asked yet */
    NONE,
    /** the access to all the files was sent to the user, who is on the page of the settings */
    ALL_FILES,
    /** the media permissions were sent to the user */
    MEDIA,
    /** nothing is left to ask */
    DONE
}
