package org.videolan.vlc.gui.guide

import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.widget.ListPopupWindow
import androidx.core.view.doOnLayout
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.MLServiceLocator
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.vlc.R
import org.videolan.vlc.database.MediaDatabase
import org.videolan.vlc.gui.video.VideoPlayerActivity
import org.videolan.vlc.guide.EpgGrid
import org.videolan.vlc.guide.GuideChannel
import org.videolan.vlc.guide.GuideData
import org.videolan.vlc.guide.GuideLogos
import org.videolan.vlc.guide.GuideRepository
import org.videolan.vlc.guide.Programme
import org.videolan.vlc.mediadb.models.CustomGuide
import org.videolan.vlc.media.MediaUtils
import org.videolan.vlc.media.player.LiveChannels
import org.videolan.vlc.recording.BackgroundRecordings
import org.videolan.vlc.recording.RecordingSchedule
import org.videolan.vlc.util.StreamSafety
import org.videolan.vlc.util.StreamTrust

/**
 * The channels of a custom guide with what is on now and what comes next.
 * A tap plays the channel, a long press records it or one of its shows ([GuideRecordDialog]).
 * In the grid a tap on a show tells what it is, and a long press on it records or schedules it (by whether it is on now or
 * later) or gives its summary from the internet ([GuideSummaryDialog]).
 * Pull down to download the guide again.
 * In landscape a guide that has programmes is shown as a grid, as in a TV guide: the channels down the left and the hours
 * across the top ([GuideGridAdapter]). In portrait, and for a guide without programmes, it is the list.
 * When the source of the guide is not encrypted or is on a private network, a banner says so (it does not block
 * anything) and the first play or recording of a channel asks to trust the source ([UntrustedSourceDialog]).
 * Hosted by [org.videolan.vlc.gui.SecondaryActivity].
 */
class GuideChannelsFragment : Fragment() {

    private var data: GuideData? = null
    private var group: String? = null
    private var currentGuide: CustomGuide? = null

    /** What the address of the guide and the addresses of its channels have to be warned about */
    private var sourceRisks: Set<StreamSafety.Risk> = emptySet()
    private lateinit var adapter: ChannelAdapter
    private lateinit var status: TextView
    private lateinit var warning: TextView
    private lateinit var refresh: SwipeRefreshLayout
    private lateinit var search: EditText
    private lateinit var groupSpinner: Spinner
    private lateinit var listView: RecyclerView

    // The landscape view of a guide that has programmes: a grid with the hours across the top. The portrait layout has none of these.
    private var gridScroll: HorizontalScrollView? = null
    private var gridRows: RecyclerView? = null
    private var gridRuler: EpgRulerView? = null
    private var gridNowLine: View? = null
    private var gridAdapter: GuideGridAdapter? = null

    /** The drop-down of a show, while it is open: it is closed when the screen goes */
    private var programmeMenu: ListPopupWindow? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
            inflater.inflate(R.layout.guide_channels_fragment, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        status = view.findViewById(R.id.guide_status)
        warning = view.findViewById(R.id.guide_source_warning)
        refresh = view.findViewById(R.id.guide_refresh)
        search = view.findViewById(R.id.guide_search)
        groupSpinner = view.findViewById(R.id.guide_group)
        val list = view.findViewById<RecyclerView>(R.id.guide_channels)
        adapter = ChannelAdapter(viewLifecycleOwner.lifecycleScope, ::play, ::showRecordDialog, ::showProgrammeMenu)
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter
        listView = list
        setUpGrid(view)
        // The marks on the channels that are being recorded or scheduled follow the recordings
        BackgroundRecordings.running.observe(viewLifecycleOwner) { refreshMarkers() }
        RecordingSchedule.scheduled(requireContext().applicationContext).observe(viewLifecycleOwner) { refreshMarkers() }
        refresh.setOnRefreshListener { load(true) }
        // The grid scrolls inside the pull to refresh: pulling only counts when the one that is shown is at its top
        refresh.setOnChildScrollUpCallback { _, _ -> (if (gridShown()) gridRows else listView)?.canScrollVertically(-1) ?: false }
        startClock()
        search.doAfterTextChanged { applyFilter() }
        groupSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val groups = data?.groups ?: return
                group = if (position == 0) null else groups.getOrNull(position - 1)
                applyFilter()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        load(false)
    }

    private fun load(force: Boolean) {
        val id = arguments?.getLong(KEY_GUIDE_ID) ?: 0L
        val app = requireContext().applicationContext
        refresh.isRefreshing = true
        status.visibility = View.GONE
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val guide = withContext(Dispatchers.IO) { MediaDatabase.getInstance(app).customGuideDao().get(id) }
                if (guide == null) {
                    // Removed in the meantime
                    activity?.finish()
                    return@launch
                }
                activity?.title = guide.name
                val loaded = GuideRepository.load(app, guide, force)
                currentGuide = guide
                sourceRisks = withContext(Dispatchers.Default) { StreamSafety.risksOfList(guide.m3uUrl, loaded.channels.asSequence().map { it.url }) }
                // The logos of the channels come from the playlist: those on a private network are only loaded when the guide itself is
                val privateLogos = StreamSafety.isPrivateHost(StreamSafety.hostOf(guide.m3uUrl))
                adapter.allowPrivateLogos = privateLogos
                gridAdapter?.allowPrivateLogos = privateLogos
                // and they are asked for with the same user agent and referrer as the playlist
                val logoHeaders = GuideRepository.headersFor(app, guide)
                adapter.logoHeaders = logoHeaders
                gridAdapter?.logoHeaders = logoHeaders
                updateWarning()
                data = loaded
                showGroups(loaded)
                applyFilter()
                if (loaded.channels.isEmpty()) showStatus(getString(R.string.guide_no_channels))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not load the guide $id", e)
                showStatus(getString(R.string.guide_load_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                refresh.isRefreshing = false
            }
        }
    }

    private fun showStatus(text: String) {
        status.text = text
        status.visibility = View.VISIBLE
    }

    private fun showGroups(loaded: GuideData) {
        if (loaded.groups.isEmpty()) {
            groupSpinner.visibility = View.GONE
            group = null
            return
        }
        val names = listOf(getString(R.string.guide_all_groups)) + loaded.groups
        groupSpinner.adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, names)
        groupSpinner.visibility = View.VISIBLE
    }

    private fun applyFilter() {
        val current = data ?: return
        val query = search.text?.toString()?.trim().orEmpty()
        val selected = group
        val rows = current.channels.filter { channel ->
            (selected == null || channel.group == selected) && (query.isEmpty() || channel.name.contains(query, ignoreCase = true))
        }
        val now = System.currentTimeMillis()
        if (gridScroll != null && current.hasProgrammes) {
            // Landscape, and the guide has programmes: the grid
            chooseView(true)
            layoutGrid(gridAdapter?.submit(current, rows, now) ?: false)
        } else {
            chooseView(false)
            adapter.submit(current, rows, now)
        }
    }

    /** The grid or the list. The grid only exists in the landscape layout, and only has something to show for a guide with programmes. */
    private fun chooseView(grid: Boolean) {
        gridScroll?.visibility = if (grid) View.VISIBLE else View.GONE
        listView.visibility = if (grid) View.GONE else View.VISIBLE
    }

    private fun gridShown() = gridScroll?.visibility == View.VISIBLE

    /** Finds the views of the grid in the landscape layout (the portrait layout has none) and connects them */
    private fun setUpGrid(view: View) {
        val scroll = view.findViewById<HorizontalScrollView?>(R.id.guide_grid_scroll) ?: return
        val rows = view.findViewById<RecyclerView>(R.id.guide_grid_rows)
        val grid = GuideGridAdapter(requireContext(), viewLifecycleOwner.lifecycleScope, ::play, ::showRecordDialog, ::showProgramme, ::showProgrammeMenu)
        rows.layoutManager = LinearLayoutManager(requireContext())
        rows.adapter = grid
        scroll.setOnScrollChangeListener { _, x, _, _, _ -> gridScrolled(x) }
        gridScroll = scroll
        gridRows = rows
        gridAdapter = grid
        gridRuler = view.findViewById<EpgRulerView>(R.id.guide_grid_ruler)
        gridNowLine = view.findViewById<View>(R.id.guide_grid_now)
    }

    /**
     * The rows and the ruler of the grid are as wide as the hours it covers, and the grid opens on the half hour that it
     * is now. [newHours]: the guide was loaded again, so the grid has other hours than before.
     */
    private fun layoutGrid(newHours: Boolean) {
        val scroll = gridScroll ?: return
        val rows = gridRows ?: return
        val ruler = gridRuler ?: return
        val grid = gridAdapter ?: return
        val width = grid.contentWidthPx
        for (view in arrayOf<View>(rows, ruler)) {
            val params = view.layoutParams
            if (params.width != width) {
                params.width = width
                view.layoutParams = params
            }
        }
        if (newHours) ruler.bind(grid.style, grid.window)
        scroll.doOnLayout {
            if (newHours) scroll.scrollTo((EpgGrid.offsetDp(grid.window, grid.window.opening) * grid.style.density).toInt(), 0)
            gridScrolled(scroll.scrollX)
        }
    }

    /** The grid was scrolled sideways: the rows and the ruler draw what is on screen, and the line of "now" moves with the hours */
    private fun gridScrolled(x: Int) {
        val scroll = gridScroll ?: return
        val rows = gridRows ?: return
        gridAdapter?.setShown(x, x + scroll.width, rows)
        gridRuler?.scrolledTo(x)
        updateNowLine(x, System.currentTimeMillis())
    }

    /** The line of the time that it is now: it is hidden when it is under the column of the channels or off the screen */
    private fun updateNowLine(scrollX: Int, now: Long) {
        val line = gridNowLine ?: return
        val grid = gridAdapter ?: return
        val x = grid.style.headerPx + EpgGrid.offsetDp(grid.window, now) * grid.style.density
        line.translationX = x
        val inside = x >= scrollX + grid.style.headerPx && x <= scrollX + (gridScroll?.width ?: 0)
        val wanted = if (inside) View.VISIBLE else View.INVISIBLE
        if (line.visibility != wanted) line.visibility = wanted
    }

    /** Every minute while the screen is shown: what is on, the bars and the line of "now" move on */
    private fun startClock() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                onMinute(System.currentTimeMillis())
                while (true) {
                    delay(EpgGrid.untilNextMinute(System.currentTimeMillis()))
                    onMinute(System.currentTimeMillis())
                }
            }
        }
    }

    private fun onMinute(now: Long) {
        adapter.tick(now, listView)
        val rows = gridRows
        if (rows != null) gridAdapter?.tick(now, rows)
        gridScroll?.let { updateNowLine(it.scrollX, now) }
    }

    /** The recordings changed: the marks of the channels follow */
    private fun refreshMarkers() {
        adapter.refreshMarkers()
        gridAdapter?.refreshMarkers()
    }

    /** A tap on a show of the grid: what it is, to watch it, and its summary (watching asks to trust the source in [play]) */
    private fun showProgramme(channel: GuideChannel, programme: Programme) {
        val context = context ?: return
        GuideRecordDialog.showProgramme(context, programme, watch = { play(channel) }, summary = { showSummary(programme) })
    }

    /**
     * A long press on a show, in the grid or on the line of what is on now (or next) in the list: a drop-down at it to record
     * or schedule it, and its summary. It opens under [anchor], [x] pixels from its left edge, and upward near the bottom of the screen.
     */
    private fun showProgrammeMenu(channel: GuideChannel, programme: Programme, anchor: View, x: Int) {
        val context = context ?: return
        programmeMenu?.dismiss()
        programmeMenu = GuideRecordDialog.showProgrammeMenu(context, anchor, x, channel, programme,
                guard = { proceed -> guarded(channel, proceed) },
                summary = { showSummary(programme) })
    }

    /** What recording asks first: to trust the source of the guide, when it is not encrypted or is on a private network */
    private fun guarded(channel: GuideChannel, proceed: () -> Unit) {
        val context = context ?: return
        UntrustedSourceDialog.guard(context, sourceName(), channel.url) {
            updateWarning()
            proceed()
        }
    }

    /** The summary of a show, looked up on the internet when the user asks for it */
    private fun showSummary(programme: Programme) {
        val context = context ?: return
        GuideSummaryDialog.show(context, viewLifecycleOwner.lifecycleScope, programme)
    }

    override fun onDestroyView() {
        programmeMenu?.dismiss()
        programmeMenu = null
        gridScroll = null
        gridRows = null
        gridRuler = null
        gridNowLine = null
        gridAdapter = null
        super.onDestroyView()
    }

    /** The source that "remember" is kept for: the host of the playlist of the guide */
    private fun sourceName() = currentGuide?.let { StreamTrust.sourceOf(it.m3uUrl) }

    /** The banner above the channels: what the source of the guide has to be warned about, nothing once the user trusts it */
    private fun updateWarning() {
        val context = context ?: return
        val source = sourceName()
        val trusted = source != null && StreamTrust.isTrusted(context, source)
        val lines = ArrayList<String>()
        if (!trusted) {
            if (StreamSafety.Risk.UNENCRYPTED in sourceRisks) lines.add(getString(R.string.guide_source_warning_unencrypted))
            if (StreamSafety.Risk.PRIVATE_NETWORK in sourceRisks) lines.add(getString(R.string.guide_source_warning_private))
        }
        warning.text = lines.joinToString("\n")
        warning.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun play(channel: GuideChannel) {
        val context = context ?: return
        UntrustedSourceDialog.guard(context, sourceName(), channel.url) {
            updateWarning()
            startPlayback(channel)
        }
    }

    private fun startPlayback(channel: GuideChannel) {
        val media = MLServiceLocator.getAbstractMediaWrapper(Uri.parse(channel.url))
        media.type = MediaWrapper.TYPE_STREAM
        media.title = channel.name
        // A channel that ends is a channel that broke: the player asks for it again (see PlayerEventHandler)
        LiveChannels.add(media.uri)
        if (media.uri.scheme?.startsWith("rtsp") == true) VideoPlayerActivity.start(requireContext(), media.uri)
        else MediaUtils.openMedia(activity, media)
    }

    private fun showRecordDialog(channel: GuideChannel) {
        val current = data ?: return
        val context = context ?: return
        UntrustedSourceDialog.guard(context, sourceName(), channel.url) {
            updateWarning()
            GuideRecordDialog.show(context, channel, current.programmes(channel))
        }
    }

    companion object {
        const val KEY_GUIDE_ID = "guide_id"
        private const val TAG = "VLC/GuideChannels"
    }
}

private class ChannelAdapter(
        private val scope: CoroutineScope,
        private val onClick: (GuideChannel) -> Unit,
        private val onLongClick: (GuideChannel) -> Unit,
        private val onProgrammeMenu: (GuideChannel, Programme, View, Int) -> Unit
) : RecyclerView.Adapter<ChannelAdapter.ViewHolder>() {

    private var data: GuideData? = null
    private var rows: List<GuideChannel> = emptyList()
    private var now = 0L

    /** The logos come from the playlist, so the ones on a private network (the home network, this device) are not loaded unless the guide is on one itself */
    var allowPrivateLogos = false

    /** The headers that the logos are asked for with: the user agent and the referrer of the playlist */
    var logoHeaders: Map<String, String> = emptyMap()

    fun submit(data: GuideData, rows: List<GuideChannel>, now: Long) {
        this.data = data
        this.rows = rows
        this.now = now
        notifyDataSetChanged()
    }

    /** The recordings changed: show again which channels are being recorded or scheduled */
    fun refreshMarkers() = notifyDataSetChanged()

    /** A minute went by: what is on now, how far it is and what is next change in the rows that are on screen (their logos are left alone) */
    fun tick(now: Long, recycler: RecyclerView) {
        this.now = now
        for (index in 0 until recycler.childCount) {
            val holder = recycler.getChildViewHolder(recycler.getChildAt(index)) as? ViewHolder ?: continue
            holder.showShows()
        }
    }

    override fun getItemCount() = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.guide_channel_item, parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(rows[position])

    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val logo: ImageView = view.findViewById(R.id.guide_channel_logo)
        private val number: TextView = view.findViewById(R.id.guide_channel_number)
        private val name: TextView = view.findViewById(R.id.guide_channel_name)
        private val nowLine: TextView = view.findViewById(R.id.guide_channel_now)
        private val progress: ProgressBar = view.findViewById(R.id.guide_channel_progress)
        private val live: View = view.findViewById(R.id.guide_channel_live)
        private val nextLine: TextView = view.findViewById(R.id.guide_channel_next)
        private val mark: TextView = view.findViewById(R.id.guide_channel_rec)
        private var logoJob: Job? = null
        private var channel: GuideChannel? = null
        private var currentShow: Programme? = null
        private var nextShow: Programme? = null

        fun bind(channel: GuideChannel) {
            val context = itemView.context
            this.channel = channel
            number.text = channel.number
            number.visibility = if (channel.number.isNullOrEmpty()) View.GONE else View.VISIBLE
            name.text = channel.name
            itemView.setOnClickListener { onClick(channel) }
            itemView.setOnLongClickListener {
                onLongClick(channel)
                true
            }

            live.setOnClickListener { onClick(channel) }
            live.setOnLongClickListener { holdShow(channel, currentShow, live) }
            nextLine.setOnClickListener { onClick(channel) }
            nextLine.setOnLongClickListener { holdShow(channel, nextShow, nextLine) }
            showShows()
            showMark(channel)

            logoJob?.cancel()
            logo.setImageResource(R.drawable.ic_guide_logo_placeholder)
            val location = channel.logo
            if (!location.isNullOrEmpty() && (allowPrivateLogos || !StreamSafety.isPrivateHost(StreamSafety.hostOf(location)))) {
                val headers = logoHeaders
                logoJob = scope.launch {
                    val bitmap = GuideLogos.load(context, location, 96, headers)
                    if (bitmap != null) logo.setImageBitmap(bitmap)
                }
            }
        }

        /** What is on now with a bar for how far it is, and what is next */
        fun showShows() {
            val channel = channel ?: return
            val context = itemView.context
            val (current, next) = data?.nowAndNext(channel, now) ?: Pair<Programme?, Programme?>(null, null)
            currentShow = current
            nextShow = next
            if (current != null) {
                nowLine.text = context.getString(R.string.guide_now_line, current.title, time(context, current.stop))
                nowLine.visibility = View.VISIBLE
                progress.progress = EpgGrid.progress(current, now)
                progress.visibility = View.VISIBLE
            } else {
                nowLine.visibility = View.GONE
                progress.visibility = View.GONE
            }
            if (next != null) {
                nextLine.text = context.getString(R.string.guide_next_line, next.title, time(context, next.start))
                nextLine.visibility = View.VISIBLE
            } else {
                nextLine.visibility = View.GONE
            }
        }

        /** A press and hold on the line of a show opens the drop-down of that show (the press is taken even when there is no show) */
        private fun holdShow(channel: GuideChannel, show: Programme?, anchor: View): Boolean {
            if (show != null) onProgrammeMenu(channel, show, anchor, 0)
            return true
        }

        /** "REC" when the channel is being recorded, "Scheduled" when a show of it is going to be */
        private fun showMark(channel: GuideChannel) = GuideMarks.show(mark, channel)

        private fun time(context: android.content.Context, millis: Long) =
                DateUtils.formatDateTime(context, millis, DateUtils.FORMAT_SHOW_TIME)
    }
}
