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
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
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
import kotlinx.coroutines.Dispatchers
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
import org.videolan.vlc.guide.GuideRepository
import org.videolan.vlc.guide.ListingState
import org.videolan.vlc.guide.Programme
import org.videolan.vlc.mediadb.models.CustomGuide
import org.videolan.vlc.media.MediaUtils
import org.videolan.vlc.media.player.LiveChannels
import org.videolan.vlc.recording.BackgroundRecordings
import org.videolan.vlc.recording.RecordingSchedule
import org.videolan.vlc.util.StreamSafety
import org.videolan.vlc.util.StreamTrust

/**
 * The channels of a custom guide, built like a TV guide: the channels down the left, the hours across the top and the shows
 * as blocks ([GuideGridAdapter]). On the right are the search and the details of the show that is selected: its title,
 * time, channel and description, to watch it, to record or schedule it, and its summary from the internet ([GuideSummaryDialog]).
 * The screen is always in landscape ([org.videolan.vlc.gui.GuideActivity]).
 * A tap on a show selects it, a long press on a show selects it and opens a drop-down at it to record or schedule it (by
 * whether it is on now or later) or to get its summary ([GuideRecordDialog]). A tap on a channel plays it, a long press on
 * a channel records it or one of its shows.
 * Pull down to download the guide again.
 * A guide without shows has the grid all the same, with a block that says so for each channel, and the panel says why
 * ([ListingState]).
 * When the source of the guide is not encrypted or is on a private network, a banner says so (it does not block
 * anything) and the first play or recording of a channel asks to trust the source ([UntrustedSourceDialog]).
 * Hosted by [org.videolan.vlc.gui.GuideActivity].
 */
class GuideChannelsFragment : Fragment() {

    private var data: GuideData? = null
    private var group: String? = null
    private var currentGuide: CustomGuide? = null

    /** What the address of the guide and the addresses of its channels have to be warned about */
    private var sourceRisks: Set<StreamSafety.Risk> = emptySet()
    private lateinit var status: TextView
    private lateinit var warning: TextView
    private lateinit var refresh: SwipeRefreshLayout
    private lateinit var search: EditText
    private lateinit var groupSpinner: Spinner

    // The grid: the hours scroll sideways, the channels up and down
    private lateinit var gridScroll: HorizontalScrollView
    private lateinit var gridRows: RecyclerView
    private lateinit var gridRuler: EpgRulerView
    private lateinit var gridNowLine: View
    private lateinit var gridAdapter: GuideGridAdapter

    // The details of the selected show
    private lateinit var detailHint: TextView
    private lateinit var detailContent: View
    private lateinit var detailTitle: TextView
    private lateinit var detailEpisode: TextView
    private lateinit var detailTime: TextView
    private lateinit var detailChannel: TextView
    private lateinit var detailDescription: TextView
    private lateinit var detailWatch: Button
    private lateinit var detailRecord: Button
    private lateinit var detailSummary: Button

    /** The show that is selected: its channel (by address) and when it starts. They are kept when the screen is saved. */
    private var selectedUrl: String? = null
    private var selectedStart = 0L
    private var selectedChannel: GuideChannel? = null
    private var selectedShow: Programme? = null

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
        setUpGrid(view)
        setUpDetails(view)
        if (savedInstanceState != null) {
            selectedUrl = savedInstanceState.getString(STATE_URL)
            selectedStart = savedInstanceState.getLong(STATE_START)
        }
        // The marks on the channels that are being recorded or scheduled follow the recordings
        BackgroundRecordings.running.observe(viewLifecycleOwner) { refreshMarkers() }
        RecordingSchedule.scheduled(requireContext().applicationContext).observe(viewLifecycleOwner) { refreshMarkers() }
        refresh.setOnRefreshListener { load(true) }
        // The grid scrolls inside the pull to refresh: pulling only counts when the rows are at their top
        refresh.setOnChildScrollUpCallback { _, _ -> gridRows.canScrollVertically(-1) }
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
        showDetails()
        load(false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_URL, selectedUrl)
        outState.putLong(STATE_START, selectedStart)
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
                gridAdapter.allowPrivateLogos = StreamSafety.isPrivateHost(StreamSafety.hostOf(guide.m3uUrl))
                // and they are asked for with the same user agent and referrer as the playlist
                gridAdapter.logoHeaders = GuideRepository.headersFor(app, guide)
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
        layoutGrid(gridAdapter.submit(current, rows, now))
        resolveSelection(current, rows, now)
    }

    /** Finds the views of the grid and connects them */
    private fun setUpGrid(view: View) {
        val scroll = view.findViewById<HorizontalScrollView>(R.id.guide_grid_scroll)
        val rows = view.findViewById<RecyclerView>(R.id.guide_grid_rows)
        val grid = GuideGridAdapter(requireContext(), viewLifecycleOwner.lifecycleScope, ::play, ::showRecordDialog, ::selectProgramme, ::showProgrammeMenu)
        rows.layoutManager = LinearLayoutManager(requireContext())
        rows.adapter = grid
        scroll.setOnScrollChangeListener { _, x, _, _, _ -> gridScrolled(x) }
        gridScroll = scroll
        gridRows = rows
        gridAdapter = grid
        gridRuler = view.findViewById(R.id.guide_grid_ruler)
        gridNowLine = view.findViewById(R.id.guide_grid_now)
    }

    /** Finds the views of the panel with the details of the selected show */
    private fun setUpDetails(view: View) {
        detailHint = view.findViewById(R.id.guide_detail_hint)
        detailContent = view.findViewById(R.id.guide_detail_content)
        detailTitle = view.findViewById(R.id.guide_detail_title)
        detailEpisode = view.findViewById(R.id.guide_detail_episode)
        detailTime = view.findViewById(R.id.guide_detail_time)
        detailChannel = view.findViewById(R.id.guide_detail_channel)
        detailDescription = view.findViewById(R.id.guide_detail_description)
        detailWatch = view.findViewById(R.id.guide_detail_watch)
        detailRecord = view.findViewById(R.id.guide_detail_record)
        detailSummary = view.findViewById(R.id.guide_detail_summary)
    }

    /**
     * The rows and the ruler of the grid are as wide as the hours it covers, and the grid opens on the half hour that it
     * is now. [newHours]: the guide was loaded again, so the grid has other hours than before.
     */
    private fun layoutGrid(newHours: Boolean) {
        val grid = gridAdapter
        val width = grid.contentWidthPx
        for (view in arrayOf<View>(gridRows, gridRuler)) {
            val params = view.layoutParams
            if (params.width != width) {
                params.width = width
                view.layoutParams = params
            }
        }
        if (newHours) gridRuler.bind(grid.style, grid.window)
        gridScroll.doOnLayout {
            if (newHours) gridScroll.scrollTo((EpgGrid.offsetDp(grid.window, grid.window.opening) * grid.style.density).toInt(), 0)
            gridScrolled(gridScroll.scrollX)
        }
    }

    /** The grid was scrolled sideways: the rows and the ruler draw what is on screen, and the line of "now" moves with the hours */
    private fun gridScrolled(x: Int) {
        gridAdapter.setShown(x, x + gridScroll.width, gridRows)
        gridRuler.scrolledTo(x)
        updateNowLine(x, System.currentTimeMillis())
    }

    /** The line of the time that it is now: it is hidden when it is under the column of the channels or off the screen */
    private fun updateNowLine(scrollX: Int, now: Long) {
        val grid = gridAdapter
        val x = grid.style.headerPx + EpgGrid.offsetDp(grid.window, now) * grid.style.density
        gridNowLine.translationX = x
        val inside = x >= scrollX + grid.style.headerPx && x <= scrollX + gridScroll.width
        val wanted = if (inside) View.VISIBLE else View.INVISIBLE
        if (gridNowLine.visibility != wanted) gridNowLine.visibility = wanted
    }

    /** Every minute while the screen is shown: what is on, the bars, the line of "now" and the buttons of the details move on */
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
        gridAdapter.tick(now, gridRows)
        updateNowLine(gridScroll.scrollX, now)
        showDetails()
    }

    /** The recordings changed: the marks of the channels and the buttons of the details follow */
    private fun refreshMarkers() {
        gridAdapter.refreshMarkers()
        showDetails()
    }

    /** A tap on a show of the grid, or a long press on it: it is highlighted and the panel at the right tells about it */
    private fun selectProgramme(channel: GuideChannel, programme: Programme) = setSelection(channel, programme)

    private fun setSelection(channel: GuideChannel?, show: Programme?) {
        selectedChannel = channel
        selectedShow = show
        selectedUrl = channel?.url
        selectedStart = show?.start ?: 0L
        gridAdapter.select(channel, show, gridRows)
        showDetails()
    }

    /**
     * Keeps the selected show when it is still in the rows. Otherwise (nothing was selected yet, or the show is gone or
     * filtered out) the show that is on now in the first row that has one is selected, so that the panel has something to tell.
     */
    private fun resolveSelection(current: GuideData, rows: List<GuideChannel>, now: Long) {
        var channel: GuideChannel? = null
        var show: Programme? = null
        val url = selectedUrl
        if (url != null) {
            channel = rows.firstOrNull { it.url == url }
            if (channel != null) show = current.programmes(channel).firstOrNull { it.start == selectedStart }
            if (show == null) channel = null
        }
        if (channel == null) {
            for (row in rows) {
                val airing = current.nowAndNext(row, now).first
                if (airing != null) {
                    channel = row
                    show = airing
                    break
                }
            }
        }
        setSelection(channel, show)
    }

    /** The panel at the right: what the selected show is, and what can be done with it. Without a selected show it tells what to do, or why there are no shows. */
    private fun showDetails() {
        val context = context ?: return
        val channel = selectedChannel
        val show = selectedShow
        if (channel == null || show == null) {
            detailContent.visibility = View.GONE
            detailHint.setText(hintText())
            detailHint.visibility = View.VISIBLE
            return
        }
        detailHint.visibility = View.GONE
        detailContent.visibility = View.VISIBLE
        val now = System.currentTimeMillis()
        detailTitle.text = show.title
        val episode = show.subTitle
        detailEpisode.text = episode
        detailEpisode.visibility = if (episode.isNullOrEmpty()) View.GONE else View.VISIBLE
        detailTime.text = DateUtils.formatDateRange(context, show.start, show.stop,
                DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY)
        detailChannel.text = listOfNotNull(channel.number?.takeIf { it.isNotEmpty() }, channel.name).joinToString(" ")
        val description = show.description?.trim()
        detailDescription.text = if (description.isNullOrEmpty()) getString(R.string.guide_programme_no_description) else description
        // Watching is for a show that is on (a tap on the channel plays it whatever is on)
        detailWatch.visibility = if (EpgGrid.isAiring(show, now)) View.VISIBLE else View.GONE
        detailWatch.setOnClickListener { play(channel) }
        detailSummary.setOnClickListener { showSummary(show) }
        val record = GuideRecordDialog.recordAction(context, channel, show)
        if (record == null) {
            detailRecord.visibility = View.GONE
        } else {
            detailRecord.setText(when (record.kind) {
                GuideRecordDialog.RecordKind.STOP -> R.string.evlc_guide_stop_recording
                GuideRecordDialog.RecordKind.NOW -> R.string.evlc_guide_record_now
                GuideRecordDialog.RecordKind.SCHEDULE -> R.string.evlc_guide_schedule
                GuideRecordDialog.RecordKind.UNSCHEDULE -> R.string.evlc_guide_unschedule
            })
            detailRecord.setOnClickListener { guarded(channel) { GuideRecordDialog.whenSetUp(context) { record.perform() } } }
            detailRecord.visibility = View.VISIBLE
        }
    }

    /** What the panel says while no show is selected */
    private fun hintText(): Int {
        val current = data ?: return R.string.evlc_guide_pick_show
        return when (current.listing) {
            ListingState.NO_ADDRESS -> R.string.evlc_guide_listing_none
            ListingState.FAILED -> R.string.evlc_guide_listing_failed
            ListingState.NO_MATCH -> R.string.evlc_guide_listing_no_match
            ListingState.READY -> R.string.evlc_guide_pick_show
        }
    }

    /**
     * A long press on a show of the grid: a drop-down at it to record or schedule it, and its summary. It opens under
     * [anchor], [x] pixels from its left edge, and upward near the bottom of the screen.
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
        private const val STATE_URL = "selected_url"
        private const val STATE_START = "selected_start"
    }
}
