/*
 * ************************************************************************
 *  VerticalSeekBar.kt
 * *************************************************************************
 * Copyright © 2025 VLC authors and VideoLAN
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

package org.videolan.vlc.gui.view

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewParent
import android.widget.HorizontalScrollView
import com.google.android.material.slider.Slider
import kotlin.math.abs

class VerticalSeekBar : Slider {
    private var listener: OnSliderTouchListener? = null
    var fromUser = false

    /**
     * Set when the bar sits in a horizontal scroll container (the 15 bands of the equalizer): a touch only goes to the slider
     * once it moves along the slider (up and down on the screen). A swipe sideways is left to the container, which scrolls.
     * A slider takes any touch at once and keeps its container from scrolling otherwise.
     */
    var yieldsToHorizontalScroll = false

    /** The touch that was not given to the slider yet, while it is not known whether the container scrolls or the slider moves */
    private var pendingDown: MotionEvent? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    constructor(context: Context) : super(context) {
        initialize()
    }

    constructor(context: Context, attrs: AttributeSet) : super(context, attrs) {
        initialize()
    }

    constructor(context: Context, attrs: AttributeSet, defStyle: Int) : super(context, attrs, defStyle) {
        initialize()
    }

    private fun initialize() {

    }

    override fun addOnSliderTouchListener(listener: OnSliderTouchListener) {
        this.listener = listener
        super.addOnSliderTouchListener(listener)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!yieldsToHorizontalScroll || !isEnabled) return handleTouch(event)
        // the view is rotated: the coordinates of the event are the ones of the slider, x runs along it
        val down = pendingDown
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                down?.recycle()
                pendingDown = MotionEvent.obtain(event)
                keepVerticalContainersOut()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (down != null) {
                    val along = abs(event.x - down.x)
                    val across = abs(event.y - down.y)
                    if (along > touchSlop && along >= across) {
                        // it is the slider that moves: it gets the touch from its start
                        giveToSlider(down)
                        return handleTouch(event)
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (down != null) {
                    // a tap: the slider takes the value of the place that was touched
                    giveToSlider(down)
                    return handleTouch(event)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                down?.recycle()
                pendingDown = null
            }
        }
        return handleTouch(event)
    }

    /** Gives the slider the touch that it did not get yet, from its start */
    private fun giveToSlider(down: MotionEvent) {
        pendingDown = null
        handleTouch(down)
        down.recycle()
    }

    /**
     * The strip of bands may still take this touch to scroll sideways, but not the containers above it: they scroll and drag the dialog
     * up and down, which is what a slider that takes a touch at once keeps them from doing.
     */
    private fun keepVerticalContainersOut() {
        var strip: ViewParent? = parent
        while (strip != null && strip !is HorizontalScrollView) strip = strip.parent
        // without a strip around the bar there is nothing to share the touch with
        (if (strip != null) strip.parent else parent)?.requestDisallowInterceptTouchEvent(true)
    }

    private fun handleTouch(event: MotionEvent): Boolean {

        val handled = super.onTouchEvent(event)

        if (handled) {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    fromUser = true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    fromUser = false
                }
            }
        }

        return handled
    }


    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isEnabled) {

            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) return false


            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                fromUser = true
//                //to allow snaping to save current state when modifying a band from DPAD
                listener?.onStartTrackingTouch(this)

                val direction = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) -1 else 1
                var currentProgress = value + (direction * 10F)

                if (currentProgress > valueTo) {
                    currentProgress = valueTo
                } else if (currentProgress < 0) {
                    currentProgress = 0F
                }
                value = currentProgress

                return true
            }
        }

        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val wasFromUser = fromUser
        fromUser = false
        // Like a touch release: the listeners save the new value
        if (wasFromUser && isEnabled && (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP)) {
            listener?.onStopTrackingTouch(this)
            return true
        }
        return super.onKeyUp(keyCode, event)
    }


}