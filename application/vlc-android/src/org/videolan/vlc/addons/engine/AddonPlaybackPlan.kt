package org.videolan.vlc.addons.engine

import java.util.Locale

/**
 * EVLC: add-on engine. What EVLC's own video player is given for a stream that an add-on found (an [IrResolve]): the address, the request
 * headers the player can send (the user agent and the referrer: what almost every stream needs), the first subtitle, a title, and whether the
 * address is on a local network (the person is asked first). Pure Kotlin, tested on the JVM; AddonPlayback starts the player with it.
 */
object AddonPlaybackPlan {
    class Plan(
        val url: String,
        /** only the headers the player can send: User-Agent and Referer, the first one of each */
        val headers: List<Pair<String, String>>,
        /** the names of the request headers that the player cannot send */
        val ignoredHeaders: List<String>,
        val subtitle: String?,
        val title: String,
        val onLocalNetwork: Boolean
    )

    /** The plan for [m], or null when the add-on found nothing to play. */
    fun of(m: IrResolve): Plan? {
        val url = m.url?.trim().orEmpty()
        if (!m.succeeded || url.isEmpty()) return null
        val wanted = LinkedHashMap<String, String>()
        val ignored = ArrayList<String>()
        for ((name, value) in m.headers) {
            val key = when (name.trim().lowercase(Locale.ROOT)) {
                "user-agent" -> "User-Agent"
                "referer", "referrer" -> "Referer"
                else -> null
            }
            if (key == null) ignored.add(name) else if (!wanted.containsKey(key)) wanted[key] = value
        }
        val subtitle = m.subtitles.firstOrNull { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
        val title = m.title?.trim().orEmpty().ifEmpty { "Add-on stream" }
        return Plan(url, wanted.map { it.key to it.value }, ignored, subtitle, title, m.flags.contains(IrFlag.LAN_PLAYBACK))
    }
}
