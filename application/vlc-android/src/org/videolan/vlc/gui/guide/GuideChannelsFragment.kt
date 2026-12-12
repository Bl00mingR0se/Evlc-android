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
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.MLServiceLocator
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.vlc.R
import org.videolan.vlc.database.MediaDatabase
import org.videolan.vlc.gui.video.VideoPlayerActivity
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
 * Pull down to download the guide again.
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
        adapter = ChannelAdapter(viewLifecycleOwner.lifecycleScope, ::play, ::showRecordDialog)
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter
        // The marks on the channels that are being recorded or scheduled follow the recordings
        BackgroundRecordings.running.observe(viewLifecycleOwner) { adapter.refreshMarkers() }
        RecordingSchedule.scheduled(requireContext().applicationContext).observe(viewLifecycleOwner) { adapter.refreshMarkers() }
        refresh.setOnRefreshListener { load(true) }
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
                adapter.allowPrivateLogos = StreamSafety.isPrivateHost(StreamSafety.hostOf(guide.m3uUrl))
                // and they are asked for with the same user agent and referrer as the playlist
                adapter.logoHeaders = GuideRepository.headersFor(app, guide)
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
        adapter.submit(current, rows, System.currentTimeMillis())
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
        private val onLongClick: (GuideChannel) -> Unit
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

    override fun getItemCount() = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.guide_channel_item, parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(rows[position])

    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val logo: ImageView = view.findViewById(R.id.guide_channel_logo)
        private val name: TextView = view.findViewById(R.id.guide_channel_name)
        private val nowLine: TextView = view.findViewById(R.id.guide_channel_now)
        private val nextLine: TextView = view.findViewById(R.id.guide_channel_next)
        private val mark: TextView = view.findViewById(R.id.guide_channel_rec)
        private var logoJob: Job? = null

        fun bind(channel: GuideChannel) {
            val context = itemView.context
            name.text = channel.name
            itemView.setOnClickListener { onClick(channel) }
            itemView.setOnLongClickListener {
                onLongClick(channel)
                true
            }

            val (current, next) = data?.nowAndNext(channel, now) ?: Pair<Programme?, Programme?>(null, null)
            if (current != null) {
                nowLine.text = context.getString(R.string.guide_now_line, current.title, time(context, current.stop))
                nowLine.visibility = View.VISIBLE
            } else {
                nowLine.visibility = View.GONE
            }
            if (next != null) {
                nextLine.text = context.getString(R.string.guide_next_line, next.title, time(context, next.start))
                nextLine.visibility = View.VISIBLE
            } else {
                nextLine.visibility = View.GONE
            }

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

        /** "REC" when the channel is being recorded, "Scheduled" when a show of it is going to be */
        private fun showMark(channel: GuideChannel) {
            val context = itemView.context
            when {
                BackgroundRecordings.forUri(channel.url) != null -> {
                    mark.text = context.getString(R.string.recording_indicator)
                    val size = (14 * context.resources.displayMetrics.density).toInt()
                    val dot = ContextCompat.getDrawable(context, R.drawable.ic_record)?.mutate()
                    dot?.setBounds(0, 0, size, size)
                    mark.setCompoundDrawablesRelative(dot, null, null, null)
                    mark.visibility = View.VISIBLE
                }
                RecordingSchedule.isScheduled(context.applicationContext, channel.url) -> {
                    mark.text = context.getString(R.string.guide_marker_scheduled)
                    mark.setCompoundDrawablesRelative(null, null, null, null)
                    mark.visibility = View.VISIBLE
                }
                else -> mark.visibility = View.GONE
            }
        }

        private fun time(context: android.content.Context, millis: Long) =
                DateUtils.formatDateTime(context, millis, DateUtils.FORMAT_SHOW_TIME)
    }
}
