package org.videolan.mobile.app.spike

import android.app.Activity
import android.widget.Button
import android.widget.LinearLayout

/** EVLC: add-on engine test (branch py-spike). The little that the plain test screens share. */
internal object SpikeUi {
    /** A vertical page that keeps clear of the system bars (a new Android draws the screens edge to edge). */
    @Suppress("DEPRECATION")
    fun page(activity: Activity): LinearLayout {
        val page = LinearLayout(activity)
        page.orientation = LinearLayout.VERTICAL
        page.setPadding(32, 48, 32, 32)
        page.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(32 + insets.systemWindowInsetLeft, 48 + insets.systemWindowInsetTop,
                32 + insets.systemWindowInsetRight, 32 + insets.systemWindowInsetBottom)
            insets
        }
        return page
    }

    fun button(activity: Activity, label: String, action: () -> Unit): Button {
        val b = Button(activity)
        b.text = label
        b.setOnClickListener { action() }
        return b
    }
}
