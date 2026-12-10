package com.turemanz.musicplayer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentUris
import android.content.Context
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.Visualizer
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Handler
import android.os.PowerManager
import android.provider.MediaStore
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import org.json.JSONArray

data class LocalTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val uri: Uri,
    val size: Long = 0L,
    val album: String = "",
    val addedAt: Long = 0L
)

class MusicPlaybackService : Service() {

    companion object {
        const val CHANNEL_ID = "shift_music_channel"
        const val NOTIF_ID = 2001
        const val ACTION_BT_AUTO_PLAY = "com.example.shiftwidget.ACTION_BT_AUTO_PLAY"
        const val ACTION_BT_DISCONNECTED = "com.example.shiftwidget.ACTION_BT_DISCONNECTED"
        const val ACTION_PLAY_PAUSE = "com.example.shiftwidget.ACTION_PLAY_PAUSE"
        const val ACTION_NEXT = "com.example.shiftwidget.ACTION_NEXT"
        const val ACTION_PREV = "com.example.shiftwidget.ACTION_PREV"
        const val ACTION_STOP = "com.example.shiftwidget.ACTION_STOP"
    }

    inner class LocalBinder : Binder() {
        fun getService(): MusicPlaybackService = this@MusicPlaybackService
    }

    private val binder = LocalBinder()
    private var mediaPlayer: MediaPlayer? = null
    private var equalizer: Equalizer? = null
    private var dynamicsProcessing: DynamicsProcessing? = null
    private var lastEqGains: List<Float> = List(15) { 0f }
    private val eq15Cutoffs = floatArrayOf(32f, 50f, 80f, 125f, 200f, 315f, 500f, 800f, 1250f, 2000f, 3150f, 5000f, 8000f, 12500f, 20000f)
    private var audioVisualizer: Visualizer? = null
    @Volatile private var latestSpectrum = IntArray(32)
    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var hasAudioFocus: Boolean = false
    private var pausedByTransientFocus: Boolean = false
    private var pausedByPermanentFocus: Boolean = false
    private val checkpointHandler = Handler(Looper.getMainLooper())
    private val checkpointRunnable = object : Runnable {
        override fun run() {
            if (isPlayingState) {
                savePlaybackCheckpoint()
                checkpointHandler.postDelayed(this, 2500L)
            }
        }
    }

    @Volatile var isCallActiveInService: Boolean = false
        private set
    private var wasPlayingBeforeCallInService: Boolean = false
    @Suppress("DEPRECATION")
    private var svcLegacyPhoneListener: PhoneStateListener? = null
    private var svcModernTelephonyCallback: Any? = null

    private fun handleServiceCallState(state: Int) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING,
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                if (!isCallActiveInService) {
                    isCallActiveInService = true
                    wasPlayingBeforeCallInService = isPlayingState
                    if (isPlayingState) {
                        savePlaybackCheckpoint()
                        pauseTrack(clearAutoResumeFlags = false)
                    }
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                if (isCallActiveInService) {
                    isCallActiveInService = false
                    val shouldResume = wasPlayingBeforeCallInService
                    wasPlayingBeforeCallInService = false
                    if (shouldResume) {
                        resumeOrStartFirst()
                    }
                }
            }
        }
    }

    private fun registerServiceCallObserver() {
        try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        handleServiceCallState(state)
                    }
                }
                svcModernTelephonyCallback = cb
                tm.registerTelephonyCallback(mainExecutor, cb)
            } else {
                @Suppress("DEPRECATION")
                val l = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        handleServiceCallState(state)
                    }
                }
                svcLegacyPhoneListener = l
                @Suppress("DEPRECATION")
                tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
            }
        } catch (_: Exception) {}
    }

    private fun unregisterServiceCallObserver() {
        try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (svcModernTelephonyCallback as? TelephonyCallback)?.let { tm.unregisterTelephonyCallback(it) }
            } else {
                @Suppress("DEPRECATION")
                svcLegacyPhoneListener?.let { tm.listen(it, PhoneStateListener.LISTEN_NONE) }
            }
        } catch (_: Exception) {}
    }

    fun savePlaybackCheckpoint(overridePosMs: Int? = null) {
        try {
            val tr = tracks.getOrNull(currentIndex)
            val pos = overridePosMs ?: getPositionMs()
            val prefs = getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
            val ed = prefs.edit()
                .putInt("last_track_idx", currentIndex.coerceAtLeast(0))
                .putInt("last_position_ms", pos.coerceAtLeast(0))
                .putBoolean("last_was_playing", isPlayingState)
            if (tr != null) {
                ed.putString("last_track_uri", tr.uri.toString())
                ed.putString("last_track_title", currentTitleText.ifBlank { tr.title })
            } else if (currentTitleText.isNotBlank()) {
                ed.putString("last_track_title", currentTitleText)
            }
            ed.apply()
        } catch (_: Exception) {}
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                if (isPlayingState) {
                    savePlaybackCheckpoint()
                    pausedByPermanentFocus = true
                    pausedByTransientFocus = false
                    pauseTrack()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (isPlayingState) {
                    savePlaybackCheckpoint()
                    pausedByTransientFocus = true
                    pauseTrack()
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                if (!isPlayingState && !isCallActiveInService && (pausedByTransientFocus || pausedByPermanentFocus)) {
                    pausedByTransientFocus = false
                    pausedByPermanentFocus = false
                    resumeOrStartFirst()
                }
            }
        }
    }

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val act = intent?.action ?: return
            val shouldPause = when (act) {
                AudioManager.ACTION_AUDIO_BECOMING_NOISY -> true
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> true
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                    val st = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                    st == BluetoothProfile.STATE_DISCONNECTED || st == BluetoothProfile.STATE_DISCONNECTING
                }
                else -> false
            }
            if (shouldPause && isPlayingState) {
                pauseTrack()
            }
        }
    }

    var tracks: MutableList<LocalTrack> = mutableListOf()
        private set
    var currentIndex: Int = -1
        private set
    var currentTitleText: String = ""
        private set
    var isPlayingState: Boolean = false
        private set
    var eqPresetIndex: Int = 0
        private set
    var shuffleEnabled: Boolean = false
        private set
    var repeatMode: String = "all"
    var autoAdvanceLocked: Boolean = false
    var onStateChanged: (() -> Unit)? = null

    private val mediaCallback = object : MediaSessionCompat.Callback() {
        override fun onPlay() { resumeOrStartFirst() }
        override fun onPause() { pauseTrack() }
        override fun onSkipToNext() { nextTrack() }
        override fun onSkipToPrevious() { prevTrack() }
        override fun onStop() { pauseTrack() }
        override fun onSeekTo(pos: Long) { seekToMs(pos.toInt()) }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val sp = getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
        shuffleEnabled = sp.getBoolean("shuffle_enabled", false)
        repeatMode = sp.getString("repeat_mode", "all") ?: "all"

        mediaSession = MediaSessionCompat(this, "ShiftMusicSession").apply {
            setCallback(mediaCallback, android.os.Handler(Looper.getMainLooper()))
            isActive = true
        }
        val noisyFilter = IntentFilter().apply {
            addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(becomingNoisyReceiver, noisyFilter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(becomingNoisyReceiver, noisyFilter)
        }
        loadSyncedOrScan()
        restoreSavedCheckpointState()
        registerServiceCallObserver()
        updateMediaSession(PlaybackStateCompat.STATE_PAUSED)
    }

    private fun restoreSavedCheckpointState() {
        val prefs = getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
        val savedUri = prefs.getString("last_track_uri", "") ?: ""
        val savedIdx = prefs.getInt("last_track_idx", -1)
        val savedTitle = prefs.getString("last_track_title", "") ?: ""
        if (savedUri.isNotBlank()) {
            val found = tracks.indexOfFirst { it.uri.toString() == savedUri }
            if (found >= 0) {
                currentIndex = found
                currentTitleText = savedTitle.ifBlank { tracks[found].title }
                return
            }
        }
        if (savedIdx in tracks.indices) {
            currentIndex = savedIdx
            currentTitleText = savedTitle.ifBlank { tracks[savedIdx].title }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_BT_AUTO_PLAY -> {
                loadSyncedOrScan()
                if (!isPlayingState && tracks.isNotEmpty()) {
                    startForeground(NOTIF_ID, buildNotification())
                    resumeOrStartFirst()
                }
            }
            ACTION_BT_DISCONNECTED -> {
                if (isPlayingState) pauseTrack()
            }
            ACTION_PLAY_PAUSE -> {
                if (isPlayingState) pauseTrack() else resumeOrStartFirst()
            }
            ACTION_NEXT -> nextTrack()
            ACTION_PREV -> prevTrack()
            ACTION_STOP -> {
                isPlayingState = false
                try { mediaPlayer?.let { if (it.isPlaying) it.pause() } } catch (_: Exception) {}
                mediaSession.isActive = false
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(NOTIF_ID)
                } catch (_: Exception) {}
                syncWidgetState()
                onStateChanged?.invoke()
            }
            else -> {
                MediaButtonReceiver.handleIntent(mediaSession, intent)
            }
        }
        return START_STICKY
    }


    fun getSpectrumCsv(): String {
        if (!isPlayingState) return ""
        return latestSpectrum.joinToString(",")
    }

    fun ensureVisualizer() {
        val mp = mediaPlayer ?: return
        if (audioVisualizer == null) {
            setupVisualizer(mp.audioSessionId)
        } else {
            try { audioVisualizer?.enabled = true } catch (_: Exception) {}
        }
    }

    private fun setupVisualizer(sessionId: Int) {
        try {
            audioVisualizer?.enabled = false
            audioVisualizer?.release()
        } catch (_: Exception) {}
        audioVisualizer = null
        try {
            val range = Visualizer.getCaptureSizeRange()
            val capSize = range[1].coerceAtMost(256).coerceAtLeast(range[0])
            val viz = Visualizer(sessionId).apply {
                captureSize = capSize
                setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}
                    override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                        if (fft == null || fft.size < 4 || !isPlayingState) return
                        val numBins = fft.size / 2
                        val bands = 32
                        val out = IntArray(bands)
                        for (b in 0 until bands) {
                            val t0 = b.toDouble() / bands
                            val t1 = (b + 1).toDouble() / bands
                            val i0 = (1.0 * (numBins - 1).toDouble().pow(t0)).toInt().coerceIn(1, numBins - 1)
                            val i1 = (1.0 * (numBins - 1).toDouble().pow(t1)).toInt().coerceIn(i0, numBins - 1)
                            var maxMag = 0.0
                            for (k in i0..i1) {
                                val rfk = fft[2 * k].toDouble()
                                val ifk = if (2 * k + 1 < fft.size) fft[2 * k + 1].toDouble() else 0.0
                                val mag = hypot(rfk, ifk)
                                if (mag > maxMag) maxMag = mag
                            }
                            val trebleBoost = 1.0 + (b / 31.0) * 1.4
                            val scaled = (ln(1.0 + maxMag * trebleBoost) / ln(1.0 + 180.0)) * 100.0
                            out[b] = scaled.toInt().coerceIn(0, 100)
                        }
                        latestSpectrum = out
                    }
                }, Visualizer.getMaxCaptureRate() / 2, false, true)
                enabled = true
            }
            audioVisualizer = viz
        } catch (_: Exception) {
            audioVisualizer = null
        }
    }

    private fun syncWidgetState() {
        val tr = tracks.getOrNull(currentIndex)
        val title = currentTitleText.ifBlank { tr?.title ?: "OnSound Music" }
        getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE).edit()
            .putString("widget_title", title)
            .putBoolean("widget_playing", isPlayingState)
            .putInt("last_track_idx", currentIndex)
            .putInt("widget_track_count", tracks.size)
            .apply()
        MusicWidgetProvider.updateAllWidgets(this)
    }

    fun loadSyncedOrScan() {
        val prefs = getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("synced_playlist_json", null)
        if (!raw.isNullOrBlank()) {
            try {
                val arr = JSONArray(raw)
                if (arr.length() > 0) {
                    val synced = mutableListOf<LocalTrack>()
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val uriStr = o.optString("uri", "")
                        if (uriStr.isBlank()) continue
                        synced.add(
                            LocalTrack(
                                id = i.toLong(),
                                title = o.optString("name", "Unknown"),
                                artist = "",
                                uri = Uri.parse(uriStr),
                                size = o.optLong("size", 0L)
                            )
                        )
                    }
                    if (synced.isNotEmpty()) {
                        tracks = synced
                        if (currentIndex >= tracks.size) currentIndex = 0
                        return
                    }
                }
            } catch (_: Exception) {}
        }
        scanDeviceMusic()
    }

    fun updateSyncedPlaylist(json: String) {
        val playingUri = tracks.getOrNull(currentIndex)?.uri?.toString()
        getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
            .edit().putString("synced_playlist_json", json).apply()
        loadSyncedOrScan()
        if (!playingUri.isNullOrBlank()) {
            val newIdx = tracks.indexOfFirst { it.uri.toString() == playingUri }
            if (newIdx >= 0) {
                currentIndex = newIdx
                getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
                    .edit().putInt("last_track_idx", currentIndex).apply()
            }
        }
        syncWidgetState()
    }

    fun scanDeviceMusic(): List<LocalTrack> {
        val list = mutableListOf<LocalTrack>()
        val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val pathColName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.RELATIVE_PATH
        } else {
            @Suppress("DEPRECATION")
            MediaStore.Audio.Media.DATA
        }
        val proj = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.IS_MUSIC,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            pathColName
        )
        val sel = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val junkKeywords = listOf(
            "call", "record", "voice", "sound", "notification", "ringtone",
            "alarm", "kakaotalk", "whatsapp", "telegram", "통화", "녹음", "음성",
            "_벨소리", "_ringtone", "onsound_ringtone"
        )
        try {
            contentResolver.query(uri, proj, sel, null, "${MediaStore.Audio.Media.TITLE} ASC")?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = c.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val dateCol = c.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val sizeCol = c.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val pathCol = c.getColumnIndex(pathColName)
                while (c.moveToNext()) {
                    val dur = c.getLong(durCol)
                    if (dur < 30000) continue
                    val relPath = (if (pathCol >= 0) c.getString(pathCol) else "")?.lowercase() ?: ""
                    val title = c.getString(titleCol) ?: "Unknown"
                    val titleLower = title.lowercase()
                    if (junkKeywords.any { relPath.contains(it) || titleLower.contains(it) }) continue
                    val id = c.getLong(idCol)
                    val artist = c.getString(artistCol)?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: ""
                    val album = (if (albumCol >= 0) c.getString(albumCol) else "")?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: ""
                    val sz = if (sizeCol >= 0) c.getLong(sizeCol) else 0L
                    val contentUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    val addedMs = if (dateCol >= 0) c.getLong(dateCol) * 1000L else 0L
                    list.add(LocalTrack(id, title, artist, contentUri, sz, album, addedMs))
                }
            }
        } catch (_: Exception) {
        }
        tracks = list
        if (currentIndex >= tracks.size) currentIndex = if (tracks.isNotEmpty()) 0 else -1
        syncWidgetState()
        onStateChanged?.invoke()
        return tracks
    }

    fun playDirectUri(uriStr: String, title: String, idx: Int) {
        pausedByTransientFocus = false
        pausedByPermanentFocus = false
        if (!requestAudioFocus()) return
        if (idx >= 0) currentIndex = idx
        currentTitleText = title
        getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
            .edit().putInt("last_track_idx", currentIndex.coerceAtLeast(0)).apply()
        try {
            try { audioVisualizer?.enabled = false; audioVisualizer?.release() } catch (_: Exception) {}
            audioVisualizer = null
            equalizer?.release()
        try { dynamicsProcessing?.release() } catch (_: Exception) {}
        dynamicsProcessing = null
            equalizer = null
            try { dynamicsProcessing?.release() } catch (_: Exception) {}
            dynamicsProcessing = null
            mediaPlayer?.release()
            mediaPlayer = MediaPlayer().apply {
                setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(applicationContext, Uri.parse(uriStr))
                setOnCompletionListener { onTrackCompleted() }
                prepare()
                start()
            }
            setupEqualizer(mediaPlayer!!.audioSessionId)
            setupVisualizer(mediaPlayer!!.audioSessionId)
            isPlayingState = true
            mediaSession.isActive = true
            savePlaybackCheckpoint(0)
            checkpointHandler.removeCallbacks(checkpointRunnable)
            checkpointHandler.postDelayed(checkpointRunnable, 2500L)
            updateMediaSession(PlaybackStateCompat.STATE_PLAYING, title)
            startForeground(NOTIF_ID, buildNotification(title))
            syncWidgetState()
            onStateChanged?.invoke()
        } catch (_: Exception) {
            isPlayingState = false
        }
    }

    fun resumeOrStartFirst() {
        if (tracks.isEmpty()) loadSyncedOrScan()
        if (tracks.isEmpty()) return
        val prefs = getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
        if (currentIndex < 0 || currentIndex >= tracks.size) {
            restoreSavedCheckpointState()
            if (currentIndex < 0 || currentIndex >= tracks.size) {
                currentIndex = 0
            }
        }
        val mp = mediaPlayer
        if (mp != null) {
            if (!requestAudioFocus()) return
            mp.start()
            ensureVisualizer()
            isPlayingState = true
            mediaSession.isActive = true
            checkpointHandler.removeCallbacks(checkpointRunnable)
            checkpointHandler.postDelayed(checkpointRunnable, 2500L)
            updateMediaSession(PlaybackStateCompat.STATE_PLAYING, currentTitleText)
            startForeground(NOTIF_ID, buildNotification(currentTitleText))
            syncWidgetState()
            onStateChanged?.invoke()
        } else {
            val resumePosMs = prefs.getInt("last_position_ms", 0)
            playAt(currentIndex)
            if (resumePosMs > 1000) {
                try {
                    mediaPlayer?.seekTo(resumePosMs)
                    savePlaybackCheckpoint(resumePosMs)
                } catch (_: Exception) {}
            }
        }
    }

    fun playAt(index: Int) {
        if (index !in tracks.indices) return
        val tr = tracks[index]
        playDirectUri(tr.uri.toString(), tr.title, index)
    }

    fun pauseTrack(clearAutoResumeFlags: Boolean = false) {
        if (clearAutoResumeFlags) {
            pausedByTransientFocus = false
            pausedByPermanentFocus = false
        }
        checkpointHandler.removeCallbacks(checkpointRunnable)
        val posSnapshot = getPositionMs()
        try {
            mediaPlayer?.let { if (it.isPlaying) it.pause() }
        } catch (_: Exception) {}
        isPlayingState = false
        savePlaybackCheckpoint(posSnapshot)
        updateMediaSession(PlaybackStateCompat.STATE_PAUSED, currentTitleText)
        try {
            stopForeground(STOP_FOREGROUND_DETACH)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(currentTitleText))
        } catch (_: Exception) {}
        syncWidgetState()
        onStateChanged?.invoke()
    }

    fun setPlayMode(shuffle: Boolean, repeat: String) {
        shuffleEnabled = shuffle
        repeatMode = if (repeat == "one" || repeat == "none" || repeat == "all") repeat else "all"
        getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("shuffle_enabled", shuffleEnabled)
            .putString("repeat_mode", repeatMode)
            .apply()
    }

    private fun pickRandomIndex(): Int {
        if (tracks.size <= 1) return 0
        var r = (0 until tracks.size).random()
        if (r == currentIndex) r = (currentIndex + 1) % tracks.size
        return r
    }

    private fun onTrackCompleted() {
        if (tracks.isEmpty()) return
        if (autoAdvanceLocked) {
            pauseTrack()
            seekToMs(0)
            return
        }
        when (repeatMode) {
            "one" -> {
                try {
                    mediaPlayer?.let {
                        it.seekTo(0)
                        it.start()
                        isPlayingState = true
                        updateMediaSession(PlaybackStateCompat.STATE_PLAYING, currentTitleText)
                        syncWidgetState()
                        onStateChanged?.invoke()
                        return
                    }
                } catch (_: Exception) {}
                playAt(currentIndex.coerceIn(0, tracks.size - 1))
            }
            "none" -> {
                if (shuffleEnabled && tracks.size > 1) {
                    playAt(pickRandomIndex())
                } else if (currentIndex + 1 < tracks.size) {
                    playAt(currentIndex + 1)
                } else {
                    pauseTrack()
                    seekToMs(0)
                }
            }
            else -> {
                if (shuffleEnabled && tracks.size > 1) {
                    playAt(pickRandomIndex())
                } else {
                    playAt((currentIndex + 1) % tracks.size)
                }
            }
        }
    }

    fun nextTrack() {
        if (tracks.isEmpty()) return
        val next = if (shuffleEnabled && tracks.size > 1) pickRandomIndex() else (currentIndex + 1) % tracks.size
        playAt(next)
    }

    fun prevTrack() {
        if (tracks.isEmpty()) return
        val prev = if (shuffleEnabled && tracks.size > 1) pickRandomIndex() else if (currentIndex - 1 < 0) tracks.size - 1 else currentIndex - 1
        playAt(prev)
    }

    fun getPositionMs(): Int = try { mediaPlayer?.currentPosition ?: 0 } catch (_: Exception) { 0 }
    fun getDurationMs(): Int = try { mediaPlayer?.duration ?: 0 } catch (_: Exception) { 0 }

    fun seekToMs(ms: Int) {
        try {
            mediaPlayer?.seekTo(ms)
            savePlaybackCheckpoint(ms)
            updateMediaSession(
                if (isPlayingState) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                currentTitleText
            )
        } catch (_: Exception) {}
    }

    fun setPlayerVolume(vol: Float) {
        val v = vol.coerceIn(0f, 1f)
        try { mediaPlayer?.setVolume(v, v) } catch (_: Exception) {}
    }

    fun applyCustomEqCsv(csv: String) {
        try {
            val vals = csv.split(",").mapNotNull { it.trim().toFloatOrNull() }
            if (vals.isEmpty()) return
            lastEqGains = List(15) { i ->
                val mapped = (i * vals.size) / 15
                vals.getOrElse(if (vals.size == 15) i else mapped) { 0f }.coerceIn(-12f, 12f)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val dp = dynamicsProcessing
                if (dp != null) {
                    for (b in 0 until 15) {
                        val band = DynamicsProcessing.EqBand(true, eq15Cutoffs[b], lastEqGains[b])
                        dp.setPostEqBandAllChannelsTo(b, band)
                    }
                    return
                }
            }
            val eq = equalizer ?: return
            val bands = eq.numberOfBands.toInt()
            val range = eq.bandLevelRange
            val min = range[0].toInt()
            val max = range[1].toInt()
            for (b in 0 until bands) {
                val mappedIdx = (b * lastEqGains.size) / bands
                val db = lastEqGains.getOrElse(mappedIdx) { 0f }.coerceIn(-12f, 12f)
                val lvl = ((db / 12f) * max).toInt().coerceIn(min, max).toShort()
                eq.setBandLevel(b.toShort(), lvl)
            }
        } catch (_: Exception) {}
    }

    fun applyEqPreset(presetIdx: Int) {
        eqPresetIndex = presetIdx
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && dynamicsProcessing != null) {
            applyCustomEqCsv(lastEqGains.joinToString(","))
            return
        }
        val eq = equalizer ?: return
        try {
            val bands = eq.numberOfBands.toInt()
            val range = eq.bandLevelRange
            val min = range[0].toInt()
            val max = range[1].toInt()
            for (b in 0 until bands) {
                val mappedIdx = (b * lastEqGains.size) / bands
                val db = lastEqGains.getOrElse(mappedIdx) { 0f }.coerceIn(-12f, 12f)
                val lvl = ((db / 12f) * max).toInt().coerceIn(min, max).toShort()
                eq.setBandLevel(b.toShort(), lvl)
            }
        } catch (_: Exception) {}
    }

    private fun setupEqualizer(sessionId: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val cfg = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    1,
                    false, 0,
                    false, 0,
                    true, 15,
                    true
                ).build()
                val postEq = DynamicsProcessing.Eq(true, true, 15)
                for (b in 0 until 15) {
                    postEq.setBand(b, DynamicsProcessing.EqBand(true, eq15Cutoffs[b], lastEqGains.getOrElse(b) { 0f }))
                }
                cfg.setPostEqAllChannelsTo(postEq)
                cfg.setLimiterAllChannelsTo(
                    DynamicsProcessing.Limiter(true, true, 0, 1f, 60f, 4f, -0.5f, 0f)
                )
                dynamicsProcessing = DynamicsProcessing(0, sessionId, cfg).apply { enabled = true }
                return
            } catch (_: Exception) {
                try { dynamicsProcessing?.release() } catch (_: Exception) {}
                dynamicsProcessing = null
            }
        }
        try {
            equalizer = Equalizer(0, sessionId).apply { enabled = true }
            applyEqPreset(eqPresetIndex)
        } catch (_: Exception) {}
    }

    private fun requestAudioFocus(): Boolean {
        if (hasAudioFocus) return true
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build().also { focusRequest = it }
            audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(audioFocusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        hasAudioFocus = granted
        return granted
    }

    private fun updateMediaSession(state: Int, customTitle: String? = null) {
        val tr = tracks.getOrNull(currentIndex)
        val title = (customTitle ?: tr?.title ?: "").ifBlank { "음악 재생" }
        val artistClean = tr?.artist?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: ""
        val durMs = getDurationMs().toLong().coerceAtLeast(0L)
        val posMs = getPositionMs().toLong().coerceAtLeast(0L)
        val metaBuilder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durMs)
        if (artistClean.isNotEmpty()) {
            metaBuilder.putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artistClean)
        }
        mediaSession.setMetadata(metaBuilder.build())
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_SEEK_TO
        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(state, posMs, if (state == PlaybackStateCompat.STATE_PLAYING) 1.0f else 0.0f)
                .build()
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "음악 백그라운드 재생", NotificationManager.IMPORTANCE_LOW)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    private fun serviceActionPi(reqCode: Int, actionName: String): PendingIntent {
        val intent = Intent(this, MusicPlaybackService::class.java).setAction(actionName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, reqCode, intent, flags)
        } else {
            PendingIntent.getService(this, reqCode, intent, flags)
        }
    }

    private fun buildNotification(customTitle: String? = null): Notification {
        val tr = tracks.getOrNull(currentIndex)
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val prevPi = serviceActionPi(1, ACTION_PREV)
        val playPi = serviceActionPi(2, ACTION_PLAY_PAUSE)
        val nextPi = serviceActionPi(3, ACTION_NEXT)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle((customTitle ?: tr?.title ?: "").ifBlank { "음악 재생" })
            .setContentText(tr?.artist?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: "")
            .setSmallIcon(R.drawable.ic_launcher_music)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_previous, "이전", prevPi)
            .addAction(if (isPlayingState) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play, if (isPlayingState) "일시정지" else "재생", playPi)
            .addAction(android.R.drawable.ic_media_next, "다음", nextPi)
            .setStyle(MediaStyle().setMediaSession(mediaSession.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .setOngoing(isPlayingState)
            .setDeleteIntent(serviceActionPi(4, ACTION_STOP))
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!isPlayingState) {
            super.onTaskRemoved(rootIntent)
        }
    }

    override fun onDestroy() {
        checkpointHandler.removeCallbacks(checkpointRunnable)
        savePlaybackCheckpoint()
        unregisterServiceCallObserver()
        try { unregisterReceiver(becomingNoisyReceiver) } catch (_: Exception) {}
        try { audioVisualizer?.enabled = false; audioVisualizer?.release() } catch (_: Exception) {}
        audioVisualizer = null
        equalizer?.release()
        mediaPlayer?.release()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        }
        hasAudioFocus = false
        mediaSession.release()
        super.onDestroy()
    }
}
