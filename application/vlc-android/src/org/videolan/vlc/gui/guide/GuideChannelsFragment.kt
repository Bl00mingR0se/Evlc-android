package org.videolan.vlc.gui.guide

import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.ListPopupWindow
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.doOnLayout
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.MLServiceLocator
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.vlc.R
import org.videolan.vlc.database.MediaDatabase
import org.videolan.vlc.gui.ContentActivity
import org.videolan.vlc.gui.video.VideoPlayerActivity
import org.videolan.vlc.guide.EpgGrid
import org.videolan.vlc.guide.GuideChannel
import org.videolan.vlc.guide.GuideData
import org.videolan.vlc.guide.GuideLogos
import org.videolan.vlc.guide.GuideRepository
import org.videolan.vlc.guide.ListingState
import org.videolan.vlc.guide.Programme
import org.videolan.vlc.interfaces.Filterable
import org.videolan.vlc.mediadb.models.CustomGuide
import org.videolan.vlc.media.MediaUtils
import org.videolan.vlc.media.player.LiveChannels
import org.videolan.vlc.recording.BackgroundRecordings
import org.videolan.vlc.recording.RecordingSchedule
import org.videolan.vlc.util.StreamSafety
import org.videolan.vlc.util.StreamTrust

/**
 * The channels of a custom guide, built like a TV guide: the channels down the left, the hours across the top and the shows
 * as blocks ([GuideGridAdapter]), over the whole width of the screen. The corner above the channels says which group of
 * channels is shown and opens the groups; the search of the channels is the one of the toolbar ([Filterable]). Along the
 * bottom is what the show that is selected is: its channel logo, title, time, channel and description.
 * The screen is always in landscape ([org.videolan.vlc.gui.GuideActivity]).
 * A tap on a show selects it and plays its channel, a long press on a show selects it and opens a drop-down at it: to watch it
 * when it is on, to record it (now when it is on, scheduled when it is later) and to get its summary from the internet
 * ([GuideRecordDialog], [GuideSummaryDialog]). A tap on a channel plays it, a long press on a channel records it or one of its
 * shows.
 * Pull down to download the guide again.
 * A guide without shows has the grid all the same, with a block that says so for each channel, and the strip says why
 * ([ListingState]).
 * When the source of the guide is not encrypted or is on a private network, a banner says so (it does not block
 * anything) and the first play or recording of a channel asks to trust the source ([UntrustedSourceDialog]).
 * Hosted by [org.videolan.vlc.gui.GuideActivity].
 */
class GuideChannelsFragment : Fragment(), Filterable {

    private var data: GuideData? = null
    private var group: String? = null

    /** What the search of the toolbar asks for: only the channels with this in their name are shown */
    private var query = ""
    private var currentGuide: CustomGuide? = null

    /** What the address of the guide and the addresses of its channels have to be warned about */
    private var sourceRisks: Set<StreamSafety.Risk> = emptySet()
    private lateinit var status: TextView
    private lateinit var warning: TextView
    private lateinit var refresh: SwipeRefreshLayout

    /** The corner above the channels: it says which group of channels is shown and opens the groups */
    private lateinit var groupCorner: TextView

    // The grid: the hours scroll sideways, the channels up and down
    private lateinit var gridScroll: HorizontalScrollView
    private lateinit var gridRows: RecyclerView
    private lateinit var gridRuler: EpgRulerView
    private lateinit var gridNowLine: View
    private lateinit var gridAdapter: GuideGridAdapter

    // The details of the selected show, along the bottom
    private lateinit var detailHint: TextView
    private lateinit var detailContent: View
    private lateinit var detailLogo: ImageView
    private lateinit var detailTitle: TextView
    private lateinit var detailEpisode: TextView
    private lateinit var detailTime: TextView
    private lateinit var detailChannel: TextView
    private lateinit var detailDescription: TextView

    /** The channel whose logo the strip shows, so that the logo is only loaded again for another channel */
    private var logoUrl: String? = null
    private var logoJob: Job? = null

    /** The show that is selected: its channel (by address) and when it starts. They are kept when the screen is saved. */
    private var selectedUrl: String? = null
    private var selectedStart = 0L
    private var selectedChannel: GuideChannel? = null
    private var selectedShow: Programme? = null

    /** The drop-down of a show, while it is open: it is closed when the screen goes */
    private var programmeMenu: ListPopupWindow? = null

    /** The list of groups, while it is open */
    private var groupMenu: PopupMenu? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
            inflater.inflate(R.layout.guide_channels_fragment, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        status = view.findViewById(R.id.guide_status)
        warning = view.findViewById(R.id.guide_source_warning)
        refresh = view.findViewById(R.id.guide_refresh)
        groupCorner = view.findViewById(R.id.guide_group)
        setUpGrid(view)
        setUpDetails(view)
        if (savedInstanceState != null) {
            selectedUrl = savedInstanceState.getString(STATE_URL)
            selectedStart = savedInstanceState.getLong(STATE_START)
            query = savedInstanceState.getString(STATE_QUERY).orEmpty()
            group = savedInstanceState.getString(STATE_GROUP)
        }
        // The marks on the channels that are being recorded or scheduled follow the recordings
        BackgroundRecordings.running.observe(viewLifecycleOwner) { refreshMarkers() }
        RecordingSchedule.scheduled(requireContext().applicationContext).observe(viewLifecycleOwner) { refreshMarkers() }
        refresh.setOnRefreshListener { load(true) }
        // The grid scrolls inside the pull to refresh: pulling only counts when the rows are at their top
        refresh.setOnChildScrollUpCallback { _, _ -> gridRows.canScrollVertically(-1) }
        startClock()
        groupCorner.setOnClickListener { showGroupMenu() }
        showDetails()
        load(false)
    }

    override fun onStart() {
        super.onStart()
        // The strip under the toolbar is for screens with tabs. This one has none, so it must not stay as an empty gap
        (activity as? ContentActivity)?.setTabLayoutVisibility(false)
        // The toolbar offers the search of the channels (see Filterable)
        activity?.invalidateOptionsMenu()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_URL, selectedUrl)
        outState.putLong(STATE_START, selectedStart)
        outState.putString(STATE_QUERY, query)
        outState.putString(STATE_GROUP, group)
    }

    // ---- The search of the toolbar ----

    override fun getFilterQuery(): String? = query.ifEmpty { null }

    override fun enableSearchOption() = true

    override fun filter(query: String) {
        this.query = query.trim()
        applyFilter()
    }

    override fun restoreList() {
        query = ""
        applyFilter()
    }

    override fun setSearchVisibility(visible: Boolean) {}

    override fun allowedToExpand() = true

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
                showDate()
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

    /** The guide was loaded: the group that was chosen stays when the guide still has it */
    private fun showGroups(loaded: GuideData) {
        val chosen = group
        if (chosen != null && chosen !in loaded.groups) group = null
        updateGroupCorner(loaded)
    }

    /** The corner says which group is shown. With groups to pick from it has an arrow and opens them, otherwise it only says that all channels are shown. */
    private fun updateGroupCorner(current: GuideData?) {
        val groups = current?.groups.orEmpty()
        groupCorner.text = group ?: getString(R.string.guide_all_groups)
        groupCorner.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (groups.isEmpty()) 0 else R.drawable.ic_guide_dropdown, 0)
        groupCorner.isClickable = groups.isNotEmpty()
        groupCorner.visibility = View.VISIBLE
    }

    /** The list of groups under the corner: all channels first, the group that is shown is marked */
    private fun showGroupMenu() {
        val groups = data?.groups ?: return
        if (groups.isEmpty()) return
        groupMenu?.dismiss()
        val popup = PopupMenu(requireContext(), groupCorner)
        popup.menu.add(Menu.NONE, ALL_GROUPS_ID, Menu.NONE, R.string.guide_all_groups).isChecked = group == null
        groups.forEachIndexed { index, name ->
            popup.menu.add(Menu.NONE, FIRST_GROUP_ID + index, Menu.NONE, name).isChecked = group == name
        }
        popup.menu.setGroupCheckable(Menu.NONE, true, true)
        popup.setOnMenuItemClickListener { item ->
            group = if (item.itemId == ALL_GROUPS_ID) null else groups.getOrNull(item.itemId - FIRST_GROUP_ID)
            updateGroupCorner(data)
            applyFilter()
            true
        }
        popup.setOnDismissListener { if (groupMenu === popup) groupMenu = null }
        groupMenu = popup
        popup.show()
    }

    /** The day of the first hour of the grid, under the name of the guide in the toolbar */
    private fun showDate() {
        val context = context ?: return
        (activity as? AppCompatActivity)?.supportActionBar?.subtitle = DateUtils.formatDateTime(context, gridAdapter.window.opening,
                DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL)
    }

    private fun applyFilter() {
        val current = data ?: return
        val query = this.query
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
        // The corner above the channels is as wide as the column of the channels
        groupCorner.updateLayoutParams { width = grid.style.headerPx }
    }

    /** Finds the views of the strip with the details of the selected show */
    private fun setUpDetails(view: View) {
        detailHint = view.findViewById(R.id.guide_detail_hint)
        detailContent = view.findViewById(R.id.guide_detail_content)
        detailLogo = view.findViewById(R.id.guide_detail_logo)
        detailTitle = view.findViewById(R.id.guide_detail_title)
        detailEpisode = view.findViewById(R.id.guide_detail_episode)
        detailTime = view.findViewById(R.id.guide_detail_time)
        detailChannel = view.findViewById(R.id.guide_detail_channel)
        detailDescription = view.findViewById(R.id.guide_detail_description)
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
        gridAdapter.tick(now, gridRows)
        updateNowLine(gridScroll.scrollX, now)
    }

    /** The recordings changed: the marks of the channels follow */
    private fun refreshMarkers() {
        gridAdapter.refreshMarkers()
    }

    /** A tap on a show of the grid, or a long press on it: it is highlighted and the strip along the bottom tells about it */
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
     * filtered out) the show that is on now in the first row that has one is selected, so that the strip has something to tell.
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

    /** The strip along the bottom: what the selected show is. Without a selected show it tells what to do, or why there are no shows. */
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
        detailTitle.text = show.title
        val episode = show.subTitle
        detailEpisode.text = episode
        detailEpisode.visibility = if (episode.isNullOrEmpty()) View.GONE else View.VISIBLE
        detailTime.text = DateUtils.formatDateRange(context, show.start, show.stop,
                DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY)
        detailChannel.text = listOfNotNull(channel.number?.takeIf { it.isNotEmpty() }, channel.name).joinToString(" ")
        val description = show.description?.trim()
        detailDescription.text = if (description.isNullOrEmpty()) getString(R.string.guide_programme_no_description) else description
        showLogo(channel)
    }

    /** The logo of the channel of the selected show, at the left of the strip. It is only loaded again for another channel. */
    private fun showLogo(channel: GuideChannel) {
        if (channel.url == logoUrl) return
        logoUrl = channel.url
        logoJob?.cancel()
        logoJob = null
        detailLogo.setImageResource(R.drawable.ic_guide_logo_placeholder)
        val location = channel.logo
        if (location.isNullOrEmpty() || (!gridAdapter.allowPrivateLogos && StreamSafety.isPrivateHost(StreamSafety.hostOf(location)))) return
        val headers = gridAdapter.logoHeaders
        val app = requireContext().applicationContext
        logoJob = viewLifecycleOwner.lifecycleScope.launch {
            val bitmap = GuideLogos.load(app, location, 64, headers)
            if (bitmap != null) detailLogo.setImageBitmap(bitmap)
        }
    }

    /** What the strip says while no show is selected */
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
     * A long press on a show of the grid: a drop-down at it to watch it (when it is on), to record or schedule it, and to get
     * its summary. It opens under [anchor], [x] pixels from its left edge, and upward near the bottom of the screen.
     */
    private fun showProgrammeMenu(channel: GuideChannel, programme: Programme, anchor: View, x: Int) {
        val context = context ?: return
        programmeMenu?.dismiss()
        programmeMenu = GuideRecordDialog.showProgrammeMenu(context, anchor, x, channel, programme,
                guard = { proceed -> guarded(channel, proceed) },
                watch = { play(channel) },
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
        groupMenu?.dismiss()
        groupMenu = null
        logoJob?.cancel()
        logoJob = null
        logoUrl = null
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
        private const val STATE_QUERY = "query"
        private const val STATE_GROUP = "group"

        /** The items of the list of groups: all channels, then the groups in the order of the guide */
        private const val ALL_GROUPS_ID = 1
        private const val FIRST_GROUP_ID = 2
    }
}
