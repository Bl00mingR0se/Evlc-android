/*
 * *************************************************************************
 *  SwipeDragItemTouchHelperCallback.java
 * **************************************************************************
 *  Copyright © 2015-2017 VLC authors and VideoLAN
 *  Author: Geoffrey Métais
 *
 *  This program is free software; you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation; either version 2 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program; if not, write to the Free Software
 *  Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 *  ***************************************************************************
 */

package org.videolan.vlc.gui.helpers

import android.view.MotionEvent
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import org.videolan.vlc.gui.helpers.hf.PinCodeDelegate
import org.videolan.vlc.interfaces.SwipeDragHelperAdapter

/**
 * The touch helper of the lists whose items can be moved and, by a swipe, removed (the queue of the audio and video players,
 * the history, a playlist).
 *
 * The gesture of "back" of the system is a swipe that begins at the edge of the screen. When such a swipe reaches the list, it
 * can be read as the swipe of an item, and the item is removed. Two things limit it: the swipe of an item is refused when the
 * touch began in the band of the system gestures (see [guardSystemGestures]), and a swipe that does not go far needs twice the
 * speed that the library asks for.
 */
class SwipeDragItemTouchHelperCallback(private val mAdapter: SwipeDragHelperAdapter, var longPressDragEnable: Boolean = false, private val lockedInSafeMode: Boolean = false) : ItemTouchHelper.Callback() {
    private var dragFrom = -1
    private var dragTo = -1
    var swipeEnabled = true
    var swipeAttemptListener: (() -> Unit)? = null

    /** True while the touch that goes on began in the band at the edge of the window where the system keeps its gestures */
    private var touchBeganAtEdge = false
    private val windowPosition = IntArray(2)
    private val edgeWatcher = object : RecyclerView.OnItemTouchListener {
        override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) touchBeganAtEdge = isInGestureBand(rv, e.x)
            return false
        }

        override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {}

        override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
    }

    /**
     * Makes the callback follow where each touch of the list begins: a touch that begins in the band of the system gestures
     * (at the left or at the right of the window, as wide as the system says) can still move an item up and down, but not
     * swipe it away. Without it, a swipe from any place can remove the item.
     *
     * @param recyclerView the list that the touch helper of this callback is attached to
     */
    fun guardSystemGestures(recyclerView: RecyclerView) {
        recyclerView.removeOnItemTouchListener(edgeWatcher)
        recyclerView.addOnItemTouchListener(edgeWatcher)
    }

    /**
     * @param x where the touch is, from the left of [recyclerView]
     * @return true when it is in the band of the system gestures at the left or the right of the window; false when the system
     * has no such band (the navigation with buttons, an old version of Android) or does not tell
     */
    private fun isInGestureBand(recyclerView: RecyclerView, x: Float): Boolean {
        val gestures = ViewCompat.getRootWindowInsets(recyclerView)?.getInsets(WindowInsetsCompat.Type.systemGestures()) ?: return false
        if (gestures.left <= 0 && gestures.right <= 0) return false
        recyclerView.getLocationInWindow(windowPosition)
        val inWindow = windowPosition[0] + x
        return inWindow < gestures.left || inWindow > recyclerView.rootView.width - gestures.right
    }

    override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
        val dragFlags = ItemTouchHelper.UP or ItemTouchHelper.DOWN
        val swipeFlags = if (touchBeganAtEdge) 0 else ItemTouchHelper.START or ItemTouchHelper.END
        return makeMovementFlags(dragFlags, swipeFlags)
    }

    /**
     * The speed below which a swipe that has not gone half the width of the list is not a removal. The library asks for 120 dp
     * per second, which any move of the finger has; it is doubled here. The maximum speed that it measures (800 dp per second)
     * stays above it.
     */
    override fun getSwipeEscapeVelocity(defaultValue: Float): Float = defaultValue * SWIPE_ESCAPE_VELOCITY_FACTOR

    override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
        if (lockedInSafeMode && PinCodeDelegate.pinUnlocked.value == false) {
            swipeAttemptListener?.invoke()
            return false
        }
        mAdapter.onItemMove(viewHolder.layoutPosition, target.layoutPosition)
        val fromPosition = viewHolder.layoutPosition
        val toPosition = target.layoutPosition


        if (dragFrom == -1) {
            dragFrom = fromPosition
        }
        dragTo = toPosition

        return true
    }

    override fun isLongPressDragEnabled(): Boolean {
        return longPressDragEnable
    }

    override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
        if (dragFrom != -1 && dragTo != -1 && dragFrom != dragTo) {
            mAdapter.onItemMoved(dragFrom, dragTo)
        }

        dragTo = -1
        dragFrom = dragTo
        super.clearView(recyclerView, viewHolder)
    }

    override fun isItemViewSwipeEnabled() = swipeEnabled

    override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
        mAdapter.onItemDismiss(viewHolder.layoutPosition)
    }

    private companion object {
        const val SWIPE_ESCAPE_VELOCITY_FACTOR = 2f
    }
}
