package org.videolan.vlc.guide

/**
 * The measurements of the programme grid of the guide (the landscape view): which hours the grid covers, how far from its
 * left edge a time is and which programmes fill the row of a channel. Plain Kotlin without Android classes.
 * Times are milliseconds since the epoch, distances are in density independent pixels (dp).
 */
object EpgGrid {

    const val MINUTE_MS = 60_000L
    const val HALF_HOUR_MS = 30 * MINUTE_MS
    private const val DAY_MS = 24 * 60 * MINUTE_MS

    /** What the grid covers before the half hour that it opens on: the user scrolls back to see it */
    const val BACK_MS = 60 * MINUTE_MS

    /** How long the grid is */
    const val SPAN_MS = 12 * 60 * MINUTE_MS

    /** How wide a minute is: half an hour is 120 dp */
    const val DP_PER_MINUTE = 4f

    /** The part of the day that the grid covers */
    class Window(val start: Long, val end: Long) {
        /** The half hour that the grid opens on: the left edge of the screen when it appears */
        val opening: Long get() = start + BACK_MS
    }

    /** A show in a row of the grid. [start] and [stop] are cut to the window and to the end of the show before it. */
    class Block(val programme: Programme, val start: Long, val stop: Long)

    /**
     * The window of the grid at [now]: it starts [BACK_MS] before the last half hour. [utcOffsetMs] is how far the time
     * zone is from UTC at [now], so that the half hours are the ones that the clock on the wall shows.
     */
    fun windowFor(now: Long, utcOffsetMs: Long): Window {
        val local = now + utcOffsetMs
        val half = local - local.mod(HALF_HOUR_MS) - utcOffsetMs
        val start = half - BACK_MS
        return Window(start, start + SPAN_MS)
    }

    /** How far from the left edge of the grid a time is, in dp */
    fun offsetDp(window: Window, time: Long): Float = (time - window.start).toFloat() / MINUTE_MS.toFloat() * DP_PER_MINUTE

    /** How wide the whole grid is, in dp */
    fun widthDp(window: Window): Float = offsetDp(window, window.end)

    /** The marks of the time ruler: every half hour of the window */
    fun ticks(window: Window): List<Long> {
        val ticks = ArrayList<Long>()
        var time = window.start
        while (time < window.end) {
            ticks.add(time)
            time += HALF_HOUR_MS
        }
        return ticks
    }

    /** The number of the day (counted from 1970) that [time] falls on, on the clock of a time zone that is [utcOffsetMs] from UTC */
    fun dayOf(time: Long, utcOffsetMs: Long): Long = (time + utcOffsetMs).floorDiv(DAY_MS)

    /**
     * The shows of a channel (sorted by start time) that fall in the window, as the blocks of its row. A show that
     * begins before the window or that is cut by the end of it is cut to it, a show that begins before the end of the
     * one before it is cut to start where that one stops, and a show that is hidden by the one before it is left out.
     */
    fun blocks(programmes: List<Programme>, window: Window): List<Block> {
        val blocks = ArrayList<Block>()
        var cursor = window.start
        for (programme in programmes) {
            if (programme.start >= window.end) break
            if (programme.stop <= cursor) continue
            val start = maxOf(programme.start, cursor)
            val stop = minOf(programme.stop, window.end)
            if (stop <= start) continue
            blocks.add(Block(programme, start, stop))
            cursor = stop
        }
        return blocks
    }

    /** Whether the show is on at [now] (it is over at the minute it stops) */
    fun isAiring(programme: Programme, now: Long): Boolean = programme.start <= now && now < programme.stop

    /** How far the show is at [now], from 0 (not started) to 1000 (over) */
    fun progress(programme: Programme, now: Long): Int {
        val length = programme.stop - programme.start
        if (length <= 0L) return 0
        return ((now - programme.start) * 1000L / length).coerceIn(0L, 1000L).toInt()
    }

    /** How long to wait for the next minute of the clock: a little more than that, so the minute has changed when the wait is over */
    fun untilNextMinute(now: Long): Long = MINUTE_MS - now.mod(MINUTE_MS) + 200L
}
