/*
 * E-VLC
 *
 *  This program is free software; you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation; either version 2 of the License, or
 *  (at your option) any later version.
 */

package org.videolan.vlc.remoteaccessserver

import android.os.SystemClock

/**
 * Keeps the one-time codes of the remote access from being guessed (CVE-2026-26227: a code that can be tried as often
 * and as fast as the network allows is found sooner or later).
 *
 * The check comes BEFORE the code is looked at, and every try is counted when it starts, not when it failed: a hundred
 * requests that are sent at once find the gate closed after the first few, instead of all being checked.
 * - Each address has [FREE_ATTEMPTS] tries. Every try after them closes the gate for the address for twice as long as
 *   the one before ([FIRST_LOCK_MS], 2 s, 4 s, 8 s... up to [MAX_LOCK_MS]). A correct code opens it again.
 * - Addresses of IPv6 are counted by their /64 prefix: one machine owns billions of addresses in it.
 * - Whatever the number of addresses, only [GLOBAL_MAX_ATTEMPTS] codes are tried in [GLOBAL_WINDOW_MS].
 *
 * All the times are in milliseconds of [SystemClock.elapsedRealtime], which the clock of the device cannot move.
 */
object OtpThrottle {

    /** The tries of an address that are never slowed down: a code is mistyped once or twice */
    internal const val FREE_ATTEMPTS = 3

    /** How long the gate stays closed after the first try that is too much. It doubles with each try after it. */
    internal const val FIRST_LOCK_MS = 1_000L
    internal const val MAX_LOCK_MS = 15 * 60_000L

    /** An address that did not try for this long starts again with its free tries */
    internal const val FORGET_AFTER_MS = 60 * 60_000L

    /** How many addresses are remembered at the most (the oldest are dropped first) */
    internal const val MAX_TRACKED = 2_048

    /** At most [GLOBAL_MAX_ATTEMPTS] codes are tried in this time, from all the addresses together */
    internal const val GLOBAL_WINDOW_MS = 60_000L
    internal const val GLOBAL_MAX_ATTEMPTS = 30

    private class Entry(var attempts: Int, var lockedUntil: Long, var lastAt: Long)

    private val entries = HashMap<String, Entry>()
    private val recent = ArrayList<Long>()

    /**
     * To be called before a code from [address] is checked. A call that gives 0 counts as a try.
     *
     * @return 0 when the code may be checked now, otherwise the milliseconds to wait: the code must not be checked
     * and the request is answered with "too many requests"
     */
    @Synchronized
    fun begin(address: String, now: Long = SystemClock.elapsedRealtime()): Long {
        val key = keyOf(address)
        var entry = entries[key]
        if (entry != null && now - entry.lastAt > FORGET_AFTER_MS) {
            entries.remove(key)
            entry = null
        }
        if (entry != null && now < entry.lockedUntil) return entry.lockedUntil - now

        recent.removeAll { now - it >= GLOBAL_WINDOW_MS }
        if (recent.size >= GLOBAL_MAX_ATTEMPTS) return maxOf(1L, GLOBAL_WINDOW_MS - (now - recent[0]))

        if (entry == null) {
            if (entries.size >= MAX_TRACKED) dropOldest(now)
            entry = Entry(0, 0L, now)
            entries[key] = entry
        }
        entry.attempts++
        entry.lastAt = now
        if (entry.attempts > FREE_ATTEMPTS) entry.lockedUntil = now + lockFor(entry.attempts)
        recent.add(now)
        return 0L
    }

    /** [address] gave a correct code: what was counted against it is forgotten */
    @Synchronized
    fun succeeded(address: String) {
        entries.remove(keyOf(address))
    }

    /** How long the gate is closed after the try number [attempts] (more than [FREE_ATTEMPTS]) */
    internal fun lockFor(attempts: Int): Long {
        val doublings = minOf(attempts - FREE_ATTEMPTS - 1, 20)
        return minOf(MAX_LOCK_MS, FIRST_LOCK_MS shl doublings)
    }

    private fun dropOldest(now: Long) {
        val iterator = entries.entries.iterator()
        var oldestKey: String? = null
        var oldestAt = Long.MAX_VALUE
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (now - item.value.lastAt > FORGET_AFTER_MS) {
                iterator.remove()
            } else if (item.value.lastAt < oldestAt) {
                oldestAt = item.value.lastAt
                oldestKey = item.key
            }
        }
        if (entries.size >= MAX_TRACKED && oldestKey != null) entries.remove(oldestKey)
    }

    /**
     * What an address is counted under: an IPv4 address as it is, an IPv6 address by its first 64 bits.
     * The text is only read, never resolved.
     */
    internal fun keyOf(address: String): String {
        val text = address.substringBefore('%').trim().lowercase()
        if (text.indexOf(':') < 0) return text
        // an IPv4 address written as an IPv6 one (::ffff:192.168.1.5) is that IPv4 address
        if (text.startsWith("::ffff:") && text.indexOf('.') > 0) return text.substringAfterLast(':')
        val halves = text.split("::")
        if (halves.size > 2) return text
        val head = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
        val tail = if (halves.size == 2 && halves[1].isNotEmpty()) halves[1].split(':') else emptyList()
        val groups = if (halves.size == 2) {
            val missing = 8 - head.size - tail.size
            if (missing < 1) return text
            head + List(missing) { "0" } + tail
        } else {
            head
        }
        if (groups.size != 8 || groups.any { it.isEmpty() || it.length > 4 || it.toIntOrNull(16) == null }) return text
        return groups.take(4).joinToString(":") { it.toInt(16).toString(16) } + "::/64"
    }
}
