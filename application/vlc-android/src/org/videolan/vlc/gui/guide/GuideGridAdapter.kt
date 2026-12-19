package org.videolan.vlc.gui.guide

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.videolan.vlc.R
import org.videolan.vlc.guide.EpgGrid
import org.videolan.vlc.guide.GuideChannel
import org.videolan.vlc.guide.GuideData
import org.videolan.vlc.guide.GuideLogos
import org.videolan.vlc.guide.Programme
import org.videolan.vlc.recording.RecordingSchedule
import org.videolan.vlc.util.StreamSafety
import java.util.TimeZone

/**
 * The channels of the guide as the rows of a programme grid: the channel on the left and its shows along the hours, as
 * in a TV guide. The screen around the rows scrolls the hours sideways and tells the rows about it ([setShown]); the
 * column with the channel stays at the left edge. A tap on the channel plays it, a long press on the channel or on a row
 * where there is no show is [onChannelMenu], a tap on a show selects it ([onProgramme]: the screen tells about it) and plays
 * its channel ([onPlay]) and a long press on a show selects it and opens [onProgrammeMenu] (with the view of the row and where
 * the press was in it, for the drop-down) without playing. The block of the selected show is highlighted ([select]). A row
 * without any show says so.
 */
class GuideGridAdapter(
        context: Context,
        private val scope: CoroutineScope,
        private val onPlay: (GuideChannel) -> Unit,
        private val onChannelMenu: (GuideChannel) -> Unit,
        private val onProgramme: (GuideChannel, Programme) -> Unit,
        private val onProgrammeMenu: (GuideChannel, Programme, View, Int) -> Unit
) : RecyclerView.Adapter<GuideGridAdapter.ViewHolder>() {

    val style = EpgStyle(context)

    /** The hours that the grid covers: from before the half hour that it was made in, for 12 hours */
    var window: EpgGrid.Window = windowAt(System.currentTimeMillis())
        private set

    private var data: GuideData? = null
    private var rows: List<GuideChannel> = emptyList()
    private var now = 0L

    /** What of the rows is on screen, in pixels from their left edge */
    private var shownLeft = 0
    private var shownRight = Int.MAX_VALUE

    /** The show that is selected: its block is highlighted in the row of its channel */
    private var selectedUrl: String? = null
    private var selectedStart = EpgRowView.NO_SELECTION

    /** The logos come from the playlist, so the ones on a private network are not loaded unless the guide is on one itself */
    var allowPrivateLogos = false

    /** The headers that the logos are asked for with: the user agent and the referrer of the playlist */
    var logoHeaders: Map<String, String> = emptyMap()

    /** How wide the rows are: the column with the channel and then the hours */
    val contentWidthPx: Int get() = style.headerPx + (EpgGrid.widthDp(window) * style.density).toInt()

    private fun windowAt(time: Long) = EpgGrid.windowFor(time, TimeZone.getDefault().getOffset(time).toLong())

    /** @return true when [data] is another guide than before: the grid then has new hours to show */
    fun submit(data: GuideData, rows: List<GuideChannel>, now: Long): Boolean {
        val fresh = this.data !== data
        if (fresh) window = windowAt(now)
        this.data = data
        this.rows = rows
        this.now = now
        notifyDataSetChanged()
        return fresh
    }

    /** The recordings changed: show again which channels are being recorded or scheduled */
    fun refreshMarkers() = notifyDataSetChanged()

    /** A minute went by: the show that is on, the bars and the line move on */
    fun tick(now: Long, recycler: RecyclerView) {
        this.now = now
        forEachShown(recycler) { it.setNow(now) }
    }

    /** Highlights the block of [programme] of [channel] (nothing for null), in the rows on screen and in the ones that come on screen later */
    fun select(channel: GuideChannel?, programme: Programme?, recycler: RecyclerView) {
        selectedUrl = channel?.url
        selectedStart = programme?.start ?: EpgRowView.NO_SELECTION
        forEachShown(recycler) { it.showSelection() }
    }

    /** The grid was scrolled sideways: [left] is how far and [right] the right edge of the screen, in pixels */
    fun setShown(left: Int, right: Int, recycler: RecyclerView) {
        shownLeft = left
        shownRight = right
        forEachShown(recycler) { it.applyShown() }
    }

    private fun forEachShown(recycler: RecyclerView, action: (ViewHolder) -> Unit) {
        for (index in 0 until recycler.childCount) {
            val holder = recycler.getChildViewHolder(recycler.getChildAt(index)) as? ViewHolder ?: continue
            action(holder)
        }
    }

    override fun getItemCount() = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.guide_grid_row, parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(rows[position])
        holder.applyShown()
    }

    override fun onViewRecycled(holder: ViewHolder) {
        holder.release()
    }

    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val blocks: EpgRowView = view.findViewById(R.id.guide_grid_blocks)
        private val header: View = view.findViewById(R.id.guide_grid_header)
        private val logo: ImageView = view.findViewById(R.id.guide_grid_logo)
        private val number: TextView = view.findViewById(R.id.guide_grid_number)
        private val name: TextView = view.findViewById(R.id.guide_grid_name)
        private val mark: TextView = view.findViewById(R.id.guide_grid_rec)
        private var logoJob: Job? = null
        private var channel: GuideChannel? = null

        init {
            // The hours of the row start behind this column, so it has to be as wide as the row thinks
            header.layoutParams.width = style.headerPx
            blocks.emptyText = view.context.getString(R.string.guide_grid_no_info)
        }

        fun bind(channel: GuideChannel) {
            this.channel = channel
            number.text = channel.number
            number.visibility = if (channel.number.isNullOrEmpty()) View.GONE else View.VISIBLE
            name.text = channel.name
            header.setOnClickListener { onPlay(channel) }
            header.setOnLongClickListener {
                onChannelMenu(channel)
                true
            }
            val shown = EpgGrid.blocks(data?.programmes(channel).orEmpty(), window)
            val scheduled = RecordingSchedule.all(itemView.context.applicationContext)
                    .filter { it.uri == channel.url }
                    .map { it.start }
                    .toSet()
            blocks.bind(style, window, shown, scheduled, now)
            blocks.onBlockClick = { programme ->
                // A tap on a show tells about it in the strip and starts its channel, as a tap on the channel does; the press and
                // hold is the one that only selects it and opens the menu
                onProgramme(channel, programme)
                onPlay(channel)
            }
            blocks.onBlockLongClick = { programme, x ->
                // The show that is held is the one that the screen tells about
                onProgramme(channel, programme)
                onProgrammeMenu(channel, programme, blocks, x)
            }
            blocks.onRowLongClick = { onChannelMenu(channel) }
            GuideMarks.show(mark, channel)
            showSelection()
            showLogo(channel)
        }

        /** The block of the selected show is highlighted, when it is in this row */
        fun showSelection() {
            val current = channel
            blocks.setSelected(if (current != null && current.url == selectedUrl) selectedStart else EpgRowView.NO_SELECTION)
        }

        private fun showLogo(channel: GuideChannel) {
            val context = itemView.context
            logoJob?.cancel()
            logo.setImageResource(R.drawable.ic_guide_logo_placeholder)
            val location = channel.logo
            if (!location.isNullOrEmpty() && (allowPrivateLogos || !StreamSafety.isPrivateHost(StreamSafety.hostOf(location)))) {
                val headers = logoHeaders
                logoJob = scope.launch {
                    val bitmap = GuideLogos.load(context, location, 64, headers)
                    if (bitmap != null) logo.setImageBitmap(bitmap)
                }
            }
        }

        fun setNow(now: Long) = blocks.setNow(now)

        /** The column with the channel follows the left edge of the screen, the row only draws what is on screen */
        fun applyShown() {
            header.translationX = shownLeft.toFloat()
            blocks.setShown(shownLeft, shownRight)
        }

        fun release() {
            logoJob?.cancel()
            logoJob = null
        }
    }
}
