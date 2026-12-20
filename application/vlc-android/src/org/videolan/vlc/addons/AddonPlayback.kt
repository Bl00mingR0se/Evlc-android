package org.videolan.vlc.addons

import android.content.Context
import android.net.Uri
import org.videolan.resources.PLAY_EXTRA_SUBTITLES_LOCATION
import org.videolan.vlc.addons.engine.AddonPlaybackPlan
import org.videolan.vlc.gui.video.VideoPlayerActivity
import org.videolan.vlc.util.StreamHeaders
import org.videolan.vlc.util.Util

/**
 * EVLC: add-on engine. Starts EVLC's own video player for a stream that an add-on found (the plan comes from [AddonPlaybackPlan]). The
 * request headers travel with the address in the form that StreamHeaders reads (url|User-Agent=..&Referer=..), so the player, a recording
 * and a restored queue all see them. The video plays in landscape: add-on streams are made for a wide screen, and the orientation setting
 * of the person is not changed (see VideoPlayerActivity.PLAY_EXTRA_FORCE_LANDSCAPE).
 */
object AddonPlayback {
    fun play(context: Context, plan: AddonPlaybackPlan.Plan) {
        val address = StreamHeaders.join(plan.url, plan.headers)
        val intent = VideoPlayerActivity.getIntent(context, Uri.parse(address), plan.title, false, -1)
        intent.putExtra(VideoPlayerActivity.PLAY_EXTRA_FORCE_LANDSCAPE, true)
        plan.subtitle?.let { intent.putExtra(PLAY_EXTRA_SUBTITLES_LOCATION, it) }
        context.startActivity(intent, Util.getFullScreenBundle())
    }
}
