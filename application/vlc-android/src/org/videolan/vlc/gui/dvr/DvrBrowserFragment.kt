package org.videolan.vlc.gui.dvr

import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.medialibrary.MLServiceLocator
import org.videolan.vlc.R
import org.videolan.vlc.cloud.CloudDvr
import org.videolan.vlc.media.MediaUtils
import org.videolan.vlc.recording.DvrRecording
import org.videolan.vlc.recording.DvrRecordings
import org.videolan.vlc.recording.DvrStorage
import org.videolan.vlc.recording.RecordingLocation
import org.videolan.vlc.recording.RecordingSetup
import org.videolan.vlc.util.FileUtils

/**
 * The DVR browser: the recordings that are saved on this phone, the space that is left where they are saved, and a way to
 * delete them. A tap plays a recording, the bin deletes it after a confirmation, pulling down lists them again. Until the
 * user chose where recordings go (see [RecordingSetup]) it only says so and offers the settings.
 * With a drive as the save location ([RecordingLocation]) a recording is not kept on the phone: this list only has the
 * recordings that wait to be uploaded to the drive, and the page says so. (Listing and playing what the drive holds is not
 * in this screen yet.)
 * Hosted by [org.videolan.vlc.gui.SecondaryActivity], opened from the More tab.
 */
class DvrBrowserFragment : Fragment() {

    private lateinit var adapter: DvrAdapter
    private lateinit var refresh: SwipeRefreshLayout
    private lateinit var header: View
    private lateinit var storageText: TextView
    private lateinit var storageBar: ProgressBar
    private lateinit var summary: TextView
    private lateinit var message: View
    private lateinit var status: TextView
    private lateinit var openSettings: Button
    private var loadJob: Job? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
            inflater.inflate(R.layout.dvr_browser_fragment, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        header = view.findViewById(R.id.dvr_header)
        storageText = view.findViewById(R.id.dvr_storage_text)
        storageBar = view.findViewById(R.id.dvr_storage_bar)
        summary = view.findViewById(R.id.dvr_summary)
        refresh = view.findViewById(R.id.dvr_refresh)
        message = view.findViewById(R.id.dvr_message)
        status = view.findViewById(R.id.dvr_status)
        openSettings = view.findViewById(R.id.dvr_open_settings)
        val list = view.findViewById<RecyclerView>(R.id.dvr_list)
        adapter = DvrAdapter(::play, ::askToDelete)
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter
        refresh.setOnRefreshListener { load() }
        openSettings.setOnClickListener { RecordingSetup.openSettings(requireContext()) }
    }

    override fun onResume() {
        super.onResume()
        activity?.title = getString(R.string.dvr_browser)
        // Also when coming back from the settings or from a recording that was played
        load()
    }

    private fun load() {
        val app = requireContext().applicationContext
        loadJob?.cancel()
        if (!RecordingSetup.isDone(app)) {
            showNotSetUp()
            return
        }
        refresh.isRefreshing = true
        // With a drive, what is listed waits to be uploaded to it. A recording whose upload gave up is queued again.
        val drive = CloudDvr.provider(app)?.title
        RecordingLocation.startMove(app)
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (recordings, storage) = withContext(Dispatchers.IO) { DvrRecordings.list(app) to DvrRecordings.storage(app) }
                show(recordings, storage, drive)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not list the recordings", e)
                showMessage(getString(R.string.dvr_load_failed, e.message ?: e.javaClass.simpleName), false)
            } finally {
                refresh.isRefreshing = false
            }
        }
    }

    /** @param drive the name of the drive that recordings are saved to, null when they are saved to a folder */
    private fun show(recordings: List<DvrRecording>, storage: DvrStorage?, drive: String?) {
        val context = requireContext()
        header.visibility = View.VISIBLE
        if (drive != null) {
            storageText.text = getString(R.string.dvr_storage_cloud, drive)
            storageBar.visibility = View.GONE
        } else if (storage != null && storage.total > 0L) {
            storageText.text = getString(R.string.dvr_storage,
                    Formatter.formatShortFileSize(context, storage.free), Formatter.formatShortFileSize(context, storage.total))
            storageBar.progress = ((storage.total - storage.free) * 100L / storage.total).toInt()
            storageBar.visibility = View.VISIBLE
        } else {
            storageText.text = getString(R.string.dvr_storage_unknown)
            storageBar.visibility = View.GONE
        }
        val used = recordings.sumOf { it.size }
        summary.text = getString(if (drive != null) R.string.dvr_summary_waiting else R.string.dvr_summary, recordings.size, Formatter.formatShortFileSize(context, used))
        adapter.submit(recordings, drive != null)
        if (recordings.isEmpty()) {
            showMessage(if (drive != null) getString(R.string.dvr_empty_cloud, drive) else getString(R.string.dvr_empty), false)
        } else {
            message.visibility = View.GONE
        }
    }

    /** Recording was not set up: nothing to list, and the way to the settings where it is done */
    private fun showNotSetUp() {
        header.visibility = View.GONE
        adapter.submit(emptyList(), false)
        showMessage(getString(R.string.recording_setup_message), true)
        refresh.isRefreshing = false
    }

    private fun showMessage(text: String, withSettings: Boolean) {
        status.text = text
        openSettings.visibility = if (withSettings) View.VISIBLE else View.GONE
        message.visibility = View.VISIBLE
    }

    private fun play(recording: DvrRecording) {
        val app = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            // A recording in a folder has a content address: the player gets it in a form that it opens (see FileUtils.getUri)
            val uri: Uri? = try {
                withContext(Dispatchers.IO) { if (recording.uri.scheme == "content") FileUtils.getUri(recording.uri) else recording.uri }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not open ${recording.name}", e)
                null
            }
            if (uri == null) {
                Toast.makeText(app, R.string.dvr_play_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            val media = MLServiceLocator.getAbstractMediaWrapper(uri)
            media.title = recording.title
            MediaUtils.openMedia(activity, media)
        }
    }

    private fun askToDelete(recording: DvrRecording) {
        val app = requireContext().applicationContext
        val text = buildString {
            append(getString(R.string.dvr_delete_message, recording.title))
            // With a drive, what is listed has not reached the drive: deleting it removes the only copy
            val drive = CloudDvr.provider(app)?.title
            if (drive != null) append("\n\n").append(getString(R.string.dvr_delete_waiting, drive))
        }
        AlertDialog.Builder(requireContext())
                .setTitle(R.string.dvr_delete_title)
                .setMessage(text)
                .setPositiveButton(R.string.delete) { _, _ -> delete(recording) }
                .setNegativeButton(R.string.cancel, null)
                .show()
    }

    private fun delete(recording: DvrRecording) {
        val app = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val deleted = withContext(Dispatchers.IO) { DvrRecordings.delete(app, recording) }
            Toast.makeText(app, if (deleted) R.string.dvr_deleted else R.string.dvr_delete_failed, Toast.LENGTH_SHORT).show()
            // The list and the space that is left change
            load()
        }
    }

    companion object {
        private const val TAG = "VLC/DvrBrowser"
    }
}

private class DvrAdapter(
        private val onClick: (DvrRecording) -> Unit,
        private val onDelete: (DvrRecording) -> Unit
) : RecyclerView.Adapter<DvrAdapter.ViewHolder>() {

    private var rows: List<DvrRecording> = emptyList()

    /** True when the rows are recordings that wait to be uploaded to the drive that recordings are saved to */
    private var waiting = false

    fun submit(rows: List<DvrRecording>, waiting: Boolean) {
        this.rows = rows
        this.waiting = waiting
        notifyDataSetChanged()
    }

    override fun getItemCount() = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.dvr_recording_item, parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(rows[position])

    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.dvr_item_title)
        private val info: TextView = view.findViewById(R.id.dvr_item_info)
        private val delete: View = view.findViewById(R.id.dvr_item_delete)

        fun bind(recording: DvrRecording) {
            val context = itemView.context
            title.text = recording.title
            val date = DateUtils.formatDateTime(context, recording.recordedAt,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL)
            val size = if (recording.size > 0L) Formatter.formatShortFileSize(context, recording.size) else null
            info.text = when {
                size == null -> date
                waiting -> context.getString(R.string.dvr_item_info_waiting, date, size)
                recording.place == DvrRecording.Place.APP -> context.getString(R.string.dvr_item_info_app, date, size)
                else -> context.getString(R.string.dvr_item_info, date, size)
            }
            itemView.setOnClickListener { onClick(recording) }
            delete.setOnClickListener { onDelete(recording) }
        }
    }
}
