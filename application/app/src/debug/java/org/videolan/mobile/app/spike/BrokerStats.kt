package org.videolan.mobile.app.spike

/**
 * EVLC: add-on engine test (branch py-spike). What the add-ons asked the network for through the broker, per host and port: how often,
 * what came of it (connected, refused by the policy, failed) and how much data went each way. For the test screens: the person sees
 * where an add-on tried to go. Plain data, nothing from Android in it.
 */
class BrokerStats {
    companion object {
        const val OK = "ok"
        const val BLOCKED = "blocked"
        const val FAILED = "failed"
        private const val MAX_ENTRIES = 300
        private const val MAX_LINES = 100
        private const val MAX_HOST_CHARS = 100
        private const val MAX_REASON_CHARS = 160

        fun size(bytes: Long): String = when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> (bytes / 1024L).toString() + " kB"
            else -> (bytes / (1024L * 1024L)).toString() + " MB"
        }
    }

    private class Entry {
        var ok = 0
        var blocked = 0
        var failed = 0
        var reason = ""
        var up = 0L
        var down = 0L
    }

    private val entries = LinkedHashMap<String, Entry>()

    // the host comes from an add-on: only plain characters, and not too many of them
    private fun keyOf(host: String, port: Int): String = host.take(MAX_HOST_CHARS).filter { it.code in 33..126 } + ":" + port

    @Synchronized
    fun record(host: String, port: Int, outcome: String, reason: String = "") {
        val key = keyOf(host, port)
        val e = entries[key] ?: if (entries.size >= MAX_ENTRIES) return else Entry().also { entries[key] = it }
        when (outcome) {
            OK -> e.ok++
            BLOCKED -> e.blocked++
            else -> e.failed++
        }
        if (outcome != OK) e.reason = reason.filter { it.code >= 32 }.take(MAX_REASON_CHARS)
    }

    @Synchronized
    fun bytes(host: String, port: Int, up: Long, down: Long) {
        val e = entries[keyOf(host, port)] ?: return
        e.up += up
        e.down += down
    }

    @Synchronized
    fun reset() {
        entries.clear()
    }

    /** How many connections were asked for (whatever came of it) */
    @Synchronized
    fun connections(): Int = entries.values.sumOf { it.ok + it.blocked + it.failed }

    /** One line a host and port, the refused and failed ones first. Empty when nothing was asked for. */
    @Synchronized
    fun summary(): String {
        if (entries.isEmpty()) return ""
        val ok = entries.values.sumOf { it.ok }
        val blocked = entries.values.sumOf { it.blocked }
        val failed = entries.values.sumOf { it.failed }
        val sb = StringBuilder("network: ").append(entries.size).append(" places, ").append(ok + blocked + failed).append(" connections (")
            .append(ok).append(" ok, ").append(blocked).append(" refused, ").append(failed).append(" failed)\n")
        val ordered = entries.entries.sortedWith(
            compareBy<Map.Entry<String, Entry>>({ if (it.value.blocked > 0) 0 else if (it.value.failed > 0) 1 else 2 }, { -(it.value.ok + it.value.blocked + it.value.failed) }, { it.key })
        )
        var lines = 0
        for ((key, e) in ordered) {
            if (lines++ >= MAX_LINES) {
                sb.append("... and ").append(ordered.size - MAX_LINES).append(" more\n")
                break
            }
            sb.append(if (e.blocked > 0) "REFUSED " else if (e.failed > 0) "FAILED  " else "ok      ").append(key).append("  ").append(e.ok).append(" ok")
            if (e.failed > 0) sb.append(", ").append(e.failed).append(" failed")
            if (e.blocked > 0) sb.append(", ").append(e.blocked).append(" refused")
            if (e.up + e.down > 0) sb.append(", sent ").append(size(e.up)).append(", got ").append(size(e.down))
            if (e.reason.isNotEmpty()) sb.append(" [").append(e.reason).append("]")
            sb.append('\n')
        }
        return sb.toString().trimEnd()
    }
}
