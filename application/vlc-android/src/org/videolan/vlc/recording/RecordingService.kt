package org.videolan.vlc.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.text.format.DateUtils
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.FactoryManager
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.interfaces.IMediaFactory
import org.videolan.resources.NotificationIds
import org.videolan.resources.VLCInstance
import org.videolan.resources.util.startForegroundCompat
import org.videolan.resources.util.stopForegroundCompat
import org.videolan.tools.AppScope
import org.videolan.tools.HTTP_USER_AGENT
import org.videolan.tools.Settings
import org.videolan.vlc.BuildConfig
import org.videolan.vlc.R
import org.videolan.vlc.util.StreamHeaders
import org.videolan.vlc.util.StreamSafety
import org.videolan.vlc.StartActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Records streams in the background, whatever the app is playing and even when it is closed or the screen is off.
 *
 * Each recording has a player of its own that writes the stream to a `.ts` file without showing it (stream output
 * `std{access=file,mux=ts}`, nothing is re-encoded). When it ends, the file is handed to [RecordingExportWorker], which
 * moves it to the recordings folder. A recording ends at its end time, when it is stopped, or when the stream ends
 * (a stream that drops before the end time is connected again a few times).
 * It is started with [start] and stopped with [stop].
 */
class RecordingService : Service() {

    private class Recorder(val recording: BackgroundRecordings.Recording) {
        var player: MediaPlayer? = null
        var timer: Job? = null
        var retries = 0
        var lastSize = 0L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recorders = LinkedHashMap<String, Recorder>()
    private val mediaFactory by lazy { FactoryManager.getFactory(IMediaFactory.factoryId) as IMediaFactory }
    private var wakeLock: PowerManager.WakeLock? = null

    /** Recordings that are being closed: the service stays until the files are handed over */
    private var closing = 0

    /** Looks at the free space while recordings run */
    private var spaceWatch: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // What a recording left behind when the app was stopped in the middle of it is handed over now
        RecordingManager.recoverLeftovers(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_START -> {
                // Android wants the notification right after startForegroundService
                if (!startForegroundCompat(NotificationIds.RECORDING, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                begin(intent)
            }
            ACTION_STOP -> {
                val id = intent.getStringExtra(EXTRA_ID)
                if (id == null) recorders.keys.toList().forEach { finish(it) } else finish(id)
            }
        }
        afterChange()
        return START_NOT_STICKY
    }

    /** Android 15 limits how long a data synchronisation service may run: end the recordings before it is stopped by force. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        recorders.keys.toList().forEach { finish(it) }
    }

    override fun onDestroy() {
        recorders.values.toList().forEach { recorder ->
            recorder.timer?.cancel()
            release(recorder.player)
            val file = recorder.recording.file
            if (file.length() > 0L) RecordingExportWorker.enqueue(applicationContext, file)
        }
        recorders.clear()
        BackgroundRecordings.publish(emptyList())
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun begin(intent: Intent) {
        val uri = intent.getStringExtra(EXTRA_URI) ?: return
        val endsAt = intent.getLongExtra(EXTRA_ENDS_AT, 0L)
        val running = recorders.values.firstOrNull { it.recording.uri == uri }
        if (running != null) {
            extend(running, endsAt)
            return
        }
        val channel = intent.getStringExtra(EXTRA_CHANNEL) ?: uri
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val dir = RecordingManager.recordingsDir(this)
        if (dir == null) {
            toast(getString(R.string.recording_unavailable))
            return
        }
        // A recording that fills the storage damages everything else on the phone: it does not start without room
        if (RecordingManager.lacksSpaceToStart(this)) {
            toast(getString(R.string.recording_no_space))
            return
        }
        val now = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        val name = RecordingManager.safeName(if (title.isEmpty()) channel else "${channel}_$title")
        val recording = BackgroundRecordings.Recording(UUID.randomUUID().toString(), uri, channel, title,
                File(dir, "${stamp}_$name.ts"), now, endsAt)
        val recorder = Recorder(recording)
        acquireWakeLock()
        if (!open(recorder)) {
            toast(getString(R.string.recording_bg_failed, channel))
            return
        }
        recorders[recording.id] = recorder
        publish()
        updateNotification()
        armTimer(recorder)
        watchSpace()
        scope.launch {
            // A stream that opens but writes nothing is not recorded: say so instead of waiting for nothing
            delay(RecordingManager.NOTHING_WRITTEN_AFTER_MS)
            if (recorders[recording.id] === recorder && recording.file.length() == 0L) finish(recording.id)
        }
    }

    /**
     * The channel is already being recorded and a recording of it was asked for again, for the show that follows the
     * one that is recorded for instance: the recording that runs goes on until the later end, in the same file.
     */
    private fun extend(recorder: Recorder, endsAt: Long) {
        val recording = recorder.recording
        if (recording.endsAt == 0L) return
        if (endsAt != 0L && endsAt <= recording.endsAt) return
        recording.endsAt = endsAt
        armTimer(recorder)
        publish()
        updateNotification()
    }

    /** (Re)starts the timer that ends the recording at its end time. */
    private fun armTimer(recorder: Recorder) {
        recorder.timer?.cancel()
        val id = recorder.recording.id
        recorder.timer = scope.launch {
            delay((deadline(recorder) - System.currentTimeMillis()).coerceAtLeast(0L))
            finish(id)
        }
    }

    /** Connects the player of [recorder] to the stream. The file is opened in append mode: a new connection carries on in it. */
    private fun open(recorder: Recorder): Boolean {
        val recording = recorder.recording
        var media: IMedia? = null
        var player: MediaPlayer? = null
        return try {
            val libVLC = VLCInstance.getInstance(this)
            val headers = StreamHeaders.split(recording.uri)
            val opened = mediaFactory.getFromUri(libVLC, Uri.parse(headers.url))
            media = opened
            // The user agent that is set for the player is the one the provider is used to, and what the address itself asks for wins over it
            Settings.getInstance(this).getString(HTTP_USER_AGENT, null)?.trim()?.takeIf { StreamSafety.isSafeHeaderValue(it) }?.let {
                opened.addOption(":http-user-agent=$it")
            }
            headers.options.forEach { opened.addOption(it) }
            opened.addOption(":sout=#std{access=file{append},mux=ts,dst=${recording.file.absolutePath}}")
            // Every audio track and subtitle of the channel, not only the ones the player would pick
            opened.addOption(":sout-all")
            if (recording.uri.startsWith("http", ignoreCase = true)) opened.addOption(":http-reconnect")
            val created = MediaPlayer(libVLC)
            player = created
            created.setEventListener(object : MediaPlayer.EventListener {
                override fun onEvent(event: MediaPlayer.Event?) {
                    // Only the player that is in use counts: a player that was replaced may still report its end
                    when (event?.type) {
                        MediaPlayer.Event.EncounteredError -> scope.launch { if (recorder.player === created) onEnded(recorder, true) }
                        MediaPlayer.Event.EndReached -> scope.launch { if (recorder.player === created) onEnded(recorder, false) }
                    }
                }
            })
            created.media = opened
            created.play()
            recorder.player = created
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not start recording ${recording.channel}", e)
            // a player that was made but did not start is not kept by anyone
            if (recorder.player !== player) release(player)
            false
        } finally {
            // The player holds its own reference to the media: ours is let go whatever happened
            media?.release()
        }
    }

    /** The stream ended or failed: connect again when the recording should go on, otherwise it is over. */
    private fun onEnded(recorder: Recorder, error: Boolean) {
        val id = recorder.recording.id
        if (recorders[id] !== recorder) return
        val size = recorder.recording.file.length()
        if (size > recorder.lastSize) recorder.retries = 0
        recorder.lastSize = size
        val timeLeft = deadline(recorder) - System.currentTimeMillis()
        // A failure, or a stream that ends before the end of the show, is a dropped connection. An open recording
        // that reaches the end of its stream is simply finished.
        val dropped = error || recorder.recording.endsAt > 0L
        if (dropped && timeLeft > RETRY_MIN_LEFT_MS && recorder.retries < MAX_RETRIES) {
            recorder.retries++
            val old = recorder.player
            recorder.player = null
            // 5 s, 10 s, 20 s, 40 s, then a minute: a provider that is down is not asked again and again
            val wait = minOf(RETRY_MAX_DELAY_MS, RETRY_DELAY_MS shl (recorder.retries - 1))
            scope.launch {
                withContext(Dispatchers.IO) { release(old) }
                delay(wait)
                if (recorders[id] === recorder && !open(recorder)) finish(id)
            }
        } else {
            finish(id)
        }
    }

    /**
     * Looks at the free space while recordings run. When the storage is about to be full the recordings are ended: their
     * files are closed and handed over like those of a recording that ends at its time, nothing that was recorded is lost.
     */
    private fun watchSpace() {
        if (spaceWatch?.isActive == true) return
        spaceWatch = scope.launch {
            while (recorders.isNotEmpty()) {
                delay(RecordingManager.SPACE_CHECK_MS)
                if (recorders.isNotEmpty() && RecordingManager.runsOutOfSpace(this@RecordingService)) {
                    toast(getString(R.string.recording_no_space_stopped))
                    recorders.keys.toList().forEach { finish(it) }
                }
            }
        }
    }

    /** Ends the recording [id] and hands its file over to be moved to the recordings folder. */
    private fun finish(id: String) {
        val recorder = recorders.remove(id) ?: return
        recorder.timer?.cancel()
        val context = applicationContext
        closing++
        publish()
        // Not in the scope of the service: the files are handed over even when the service is already gone
        AppScope.launch(Dispatchers.IO) {
            release(recorder.player)
            val file = recorder.recording.file
            if (file.length() > 0L) {
                RecordingExportWorker.enqueue(context, file)
            } else {
                file.delete()
                toast(context.getString(R.string.recording_bg_failed, recorder.recording.channel))
            }
            withContext(Dispatchers.Main) {
                closing--
                afterChange()
            }
        }
        afterChange()
    }

    private fun release(player: MediaPlayer?) {
        if (player == null) return
        try {
            player.setEventListener(null)
            if (!player.isReleased) {
                player.stop()
                player.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not release a recorder", e)
        }
    }

    /** The time a recording stops at: its end time, and never later than the longest recording that is allowed. */
    private fun deadline(recorder: Recorder): Long {
        val recording = recorder.recording
        val longest = recording.startedAt + MAX_RECORDING_MS
        return if (recording.endsAt > 0L) minOf(recording.endsAt, longest) else longest
    }

    private fun publish() {
        BackgroundRecordings.publish(recorders.values.map { it.recording })
    }

    /** Updates the notification, or stops the service when nothing is recorded anymore. */
    private fun afterChange() {
        if (recorders.isNotEmpty()) {
            updateNotification()
        } else if (closing == 0) {
            // Nothing is recorded and every file was handed over
            releaseWakeLock()
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            wakeLock = getSystemService<PowerManager>()?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "evlc:recording")?.apply {
                setReferenceCounted(false)
            }
        }
        // Acquiring again restarts the time-out, which has to last as long as the longest recording that can still start
        wakeLock?.acquire(MAX_RECORDING_MS + 10 * 60 * 1000L)
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun updateNotification() {
        getSystemService<NotificationManager>()?.notify(NotificationIds.RECORDING.id, notification())
    }

    private fun notification(): Notification {
        createChannel()
        val recordings = recorders.values.map { it.recording }
        val title = when (recordings.size) {
            0 -> getString(R.string.recording_bg_starting)
            1 -> getString(R.string.recording_bg_title_one, recordings[0].channel)
            else -> getString(R.string.recording_bg_title_many, recordings.size)
        }
        val text = when (recordings.size) {
            0 -> ""
            1 -> endText(recordings[0])
            else -> recordings.joinToString { it.channel }
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 0, Intent(this, StartActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, RecordingService::class.java).setAction(ACTION_STOP), flags)
        return NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif_record)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .addAction(R.drawable.ic_notif_record, getString(R.string.recording_bg_stop), stop)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
    }

    private fun endText(recording: BackgroundRecordings.Recording): String =
            if (recording.endsAt > 0L) getString(R.string.recording_bg_until, DateUtils.formatDateTime(this, recording.endsAt, DateUtils.FORMAT_SHOW_TIME))
            else getString(R.string.recording_bg_open)

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService<NotificationManager>() ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.recording_bg_channel), NotificationManager.IMPORTANCE_LOW)
        channel.description = getString(R.string.recording_bg_channel_desc)
        manager.createNotificationChannel(channel)
    }

    private fun toast(text: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val TAG = "VLC/RecordingService"
        private const val CHANNEL_ID = "evlc_recording"
        private const val ACTION_START = "${BuildConfig.APP_ID}.recording.START"
        private const val ACTION_STOP = "${BuildConfig.APP_ID}.recording.STOP"
        private const val EXTRA_URI = "uri"
        private const val EXTRA_CHANNEL = "channel"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_ENDS_AT = "ends_at"
        private const val EXTRA_ID = "id"

        /** No recording runs longer than this: a recording without an end time would fill the storage, and Android stops the service after 6 hours. */
        private const val MAX_RECORDING_MS = 5 * 60 * 60 * 1000L + 30 * 60 * 1000L

        /** A stream that dropped is connected again after this long, a few times, while there is still time to record */
        private const val RETRY_DELAY_MS = 5_000L
        private const val RETRY_MAX_DELAY_MS = 60_000L
        private const val RETRY_MIN_LEFT_MS = 30_000L
        private const val MAX_RETRIES = 6

        /**
         * Starts recording the stream at [uri] in the background.
         * @param endsAt when to stop (milliseconds since the epoch), 0 to record until it is stopped
         */
        fun start(context: Context, uri: String, channel: String, title: String, endsAt: Long) {
            if (!RecordingSetup.isDone(context)) {
                // Recording is only available once the user chose where recordings go. The guide does not offer it before,
                // so this is a show that was scheduled before the folder or the account was removed.
                Log.w(TAG, "Not recording $channel: no recordings folder or cloud account is set up")
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(context.applicationContext, R.string.recording_setup_toast, Toast.LENGTH_LONG).show()
                }
                return
            }
            val intent = Intent(context, RecordingService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_URI, uri)
                    .putExtra(EXTRA_CHANNEL, channel)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_ENDS_AT, endsAt)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.w(TAG, "Could not start the recording service", e)
            }
        }

        /** Stops the recording [id], or every recording when [id] is null. What was recorded is saved. */
        fun stop(context: Context, id: String?) {
            val intent = Intent(context, RecordingService::class.java).setAction(ACTION_STOP)
            if (id != null) intent.putExtra(EXTRA_ID, id)
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Could not stop the recordings", e)
            }
        }
    }
}
