package org.videolan.medialibrary;

/**
 * Marks the media library that was compiled from the sources of this repository.
 *
 * The published package of VideoLAN (org.videolan.android:medialibrary-all) does not have this class. The stable build
 * joins the classes compiled from this folder with the native libraries of the published package (see
 * .github/scripts/fix-medialibrary.py), and looks for the name of this class in the finished APK to know which of the
 * two media libraries the APK holds. Nothing in the app uses the class, and it must stay in this package.
 */
public final class EvlcSource {
    /** The name of the source of the media library of this build */
    public static final String NAME = "evlc-medialibrary-source";

    private EvlcSource() {
    }
}
