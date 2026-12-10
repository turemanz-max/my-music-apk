package com.turemanz.musicplayer

import android.Manifest
import android.annotation.SuppressLint
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private var musicService: MusicPlaybackService? = null
    private var bound = false
    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        val data = result.data
        val uris = mutableListOf<Uri>()
        if (result.resultCode == RESULT_OK && data != null) {
            val clip = data.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { uris.add(it) }
                }
            } else {
                data.data?.let { uris.add(it) }
            }
        }
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val b = service as MusicPlaybackService.LocalBinder
            musicService = b.getService()
            bound = true
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            musicService = null
        }
    }

    private fun directScanFallback(): List<LocalTrack> {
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
        val junkKeywords = listOf(
            "call", "record", "voice", "sound", "notification", "ringtone",
            "alarm", "kakaotalk", "whatsapp", "telegram", "통화", "녹음", "음성"
        )
        try {
            contentResolver.query(uri, proj, "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, "${MediaStore.Audio.Media.TITLE} ASC")?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = c.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val dateCol = c.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val sizeCol = c.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val pathCol = c.getColumnIndex(pathColName)
                while (c.moveToNext()) {
                    if (c.getLong(durCol) < 30000) continue
                    val relPath = (if (pathCol >= 0) c.getString(pathCol) else "")?.lowercase() ?: ""
                    val title = c.getString(titleCol) ?: "Unknown"
                    val titleLower = title.lowercase()
                    if (junkKeywords.any { relPath.contains(it) || titleLower.startsWith(it) }) continue
                    val id = c.getLong(idCol)
                    val artist = c.getString(artistCol)?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: ""
                    val album = (if (albumCol >= 0) c.getString(albumCol) else "")?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: ""
                    val sz = if (sizeCol >= 0) c.getLong(sizeCol) else 0L
                    val contentUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    val addedMs = if (dateCol >= 0) c.getLong(dateCol) * 1000L else 0L
                    list.add(LocalTrack(id, title, artist, contentUri, sz, album, addedMs))
                }
            }
        } catch (_: Exception) {}
        return list
    }

    private val artCache = HashMap<String, String>()

    inner class ShiftAndroidBridge {
        @JavascriptInterface
        fun getTrackArtBase64(uriStr: String): String {
            if (uriStr.isBlank()) return ""
            artCache[uriStr]?.let { return it }
            return try {
                val trackUri = Uri.parse(uriStr)
                var bmp: android.graphics.Bitmap? = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        bmp = contentResolver.loadThumbnail(trackUri, android.util.Size(128, 128), null)
                    } catch (_: Exception) {}
                }
                if (bmp == null) {
                    val mmr = android.media.MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(this@MainActivity, trackUri)
                        val pic = mmr.embeddedPicture
                        if (pic != null && pic.isNotEmpty()) {
                            bmp = android.graphics.BitmapFactory.decodeByteArray(pic, 0, pic.size)
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { mmr.release() } catch (_: Exception) {}
                    }
                }
                if (bmp != null) {
                    val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, 96, 96, true)
                    val baos = java.io.ByteArrayOutputStream()
                    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 78, baos)
                    if (scaled != bmp) scaled.recycle()
                    bmp.recycle()
                    val out = "data:image/jpeg;base64," + android.util.Base64.encodeToString(baos.toByteArray(), android.util.Base64.NO_WRAP)
                    artCache[uriStr] = out
                    out
                } else {
                    artCache[uriStr] = ""
                    ""
                }
            } catch (_: Exception) {
                ""
            }
        }
        @JavascriptInterface
        fun scanDeviceMusic(): String {
            val audioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_AUDIO
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            if (ContextCompat.checkSelfPermission(this@MainActivity, audioPerm) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread { requestAppPermissions() }
                return "[]"
            }
            val list = musicService?.scanDeviceMusic() ?: directScanFallback()
            val arr = JSONArray()
            for (t in list) {
                val obj = JSONObject()
                obj.put("id", t.id)
                obj.put("title", t.title)
                obj.put("artist", t.artist)
                obj.put("album", t.album)
                obj.put("addedAt", t.addedAt)
                obj.put("uri", t.uri.toString())
                obj.put("size", t.size)
                arr.put(obj)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun syncPlaylist(json: String) {
            getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
                .edit().putString("synced_playlist_json", json).apply()
            musicService?.updateSyncedPlaylist(json)
        }

        @JavascriptInterface
        fun getSavedPlaylist(): String {
            return getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
                .getString("synced_playlist_json", "[]") ?: "[]"
        }

        @JavascriptInterface
        fun saveUiState(key: String, value: String) {
            getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
                .edit().putString("ui_" + key, value).apply()
        }

        @JavascriptInterface
        fun getUiState(key: String): String {
            return getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
                .getString("ui_" + key, "") ?: ""
        }

        @JavascriptInterface
        fun playUri(uri: String, title: String, idx: Int) {
            try {
                val fgIntent = Intent(this@MainActivity, MusicPlaybackService::class.java)
                ContextCompat.startForegroundService(this@MainActivity, fgIntent)
            } catch (_: Exception) {}
            val svc = musicService
            if (svc != null) {
                svc.playDirectUri(uri, title, idx)
            } else {
                val i = Intent(this@MainActivity, MusicPlaybackService::class.java).apply {
                    action = MusicPlaybackService.ACTION_PLAY_PAUSE
                }
                ContextCompat.startForegroundService(this@MainActivity, i)
            }
        }

        @JavascriptInterface
        fun pauseNative() {
            musicService?.pauseTrack()
        }

        @JavascriptInterface
        fun resumeNative() {
            musicService?.resumeOrStartFirst()
        }

        @JavascriptInterface
        fun setBtAutoPlay(enabled: Boolean) {
            getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("bt_auto_play", enabled).apply()
        }

        @JavascriptInterface
        fun getBtAutoPlay(): Boolean {
            return getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
                .getBoolean("bt_auto_play", true)
        }

        @JavascriptInterface
        fun getPlaybackStatus(): String {
            val svc = musicService ?: return "{}"
            val obj = JSONObject()
            obj.put("index", svc.currentIndex)
            obj.put("playing", svc.isPlayingState)
            obj.put("positionMs", svc.getPositionMs())
            obj.put("durationMs", svc.getDurationMs())
            return obj.toString()
        }

        @JavascriptInterface
        fun seekToMs(ms: Int) {
            musicService?.seekToMs(ms)
        }

        @JavascriptInterface
        fun setAutoAdvanceLocked(locked: Boolean) {
            musicService?.autoAdvanceLocked = locked
        }

        @JavascriptInterface
        fun setNativeVolume(vol: Float) {
            musicService?.setPlayerVolume(vol)
        }

        @JavascriptInterface
        fun setNativeEq(csv: String) {
            musicService?.applyCustomEqCsv(csv)
        }

        @JavascriptInterface
        fun setScreenOrientation(mode: String) {
            runOnUiThread {
                requestedOrientation = when (mode) {
                    "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
        }

        @JavascriptInterface
        fun isCallActive(): Boolean {
            return this@MainActivity.isCallActiveNow
        }

        @JavascriptInterface
        fun openExternalUrl(url: String) {
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    startActivity(intent)
                } catch (_: Exception) {
                    try {
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, Uri.parse(url)), "열기"))
                    } catch (_: Exception) {}
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestAppPermissions()

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(ShiftAndroidBridge(), "ShiftAndroid")
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = filePathCallback
                    return try {
                        val accept = fileChooserParams?.acceptTypes?.joinToString(",")?.lowercase() ?: ""
                        val isAudio = accept.contains("audio") || accept.isBlank()
                        val isImage = !isAudio && accept.contains("image")
                        val isLyrics = !isAudio && !isImage && (accept.contains(".lrc") || accept.contains(".srt") || accept.contains("text"))
                        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = when {
                                isImage -> "image/*"
                                isLyrics -> "*/*"
                                else -> "audio/*"
                            }
                            if (!isImage && !isLyrics) {
                                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                            }
                        }
                        val title = when {
                            isImage -> "배경 이미지 선택"
                            isLyrics -> "자막 파일 선택"
                            else -> "음악 파일 선택"
                        }
                        fileChooserLauncher.launch(Intent.createChooser(intent, title))
                        true
                    } catch (_: Exception) {
                        this@MainActivity.filePathCallback = null
                        false
                    }
                }
            }
            webViewClient = WebViewClient()
            loadUrl("file:///android_asset/music_player.html")
        }

        setContentView(webView)

        val svcIntent = Intent(this, MusicPlaybackService::class.java)
        startService(svcIntent)
        bindService(svcIntent, conn, Context.BIND_AUTO_CREATE)
        registerCallStateObserver()
    }

    @Volatile private var isCallActiveNow: Boolean = false
    private var wasPlayingBeforeCall: Boolean = false
    @Suppress("DEPRECATION")
    private var legacyPhoneStateListener: PhoneStateListener? = null
    private var modernTelephonyCallback: Any? = null

    private fun handleCallStateChanged(state: Int) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING,
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                if (!isCallActiveNow) {
                    isCallActiveNow = true
                    val svcPlaying = musicService?.isPlayingState == true
                    wasPlayingBeforeCall = svcPlaying
                    runOnUiThread {
                        if (::webView.isInitialized) {
                            webView.evaluateJavascript(
                                "if (window.__onsoundHandleCallPause) window.__onsoundHandleCallPause();",
                                null
                            )
                        }
                    }
                    if (svcPlaying) {
                        musicService?.pauseTrack(clearAutoResumeFlags = false)
                    }
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                if (isCallActiveNow) {
                    isCallActiveNow = false
                    val shouldResume = wasPlayingBeforeCall
                    wasPlayingBeforeCall = false
                    if (shouldResume) {
                        runOnUiThread {
                            if (::webView.isInitialized) {
                                webView.evaluateJavascript(
                                    "if (window.__onsoundHandleCallResume) window.__onsoundHandleCallResume();",
                                    null
                                )
                            }
                        }
                        musicService?.resumeOrStartFirst()
                    }
                }
            }
        }
    }

    private fun registerCallStateObserver() {
        try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        handleCallStateChanged(state)
                    }
                }
                modernTelephonyCallback = cb
                tm.registerTelephonyCallback(mainExecutor, cb)
            } else {
                @Suppress("DEPRECATION")
                val l = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        handleCallStateChanged(state)
                    }
                }
                legacyPhoneStateListener = l
                @Suppress("DEPRECATION")
                tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
            }
        } catch (_: Exception) {}
    }

    private fun unregisterCallStateObserver() {
        try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (modernTelephonyCallback as? TelephonyCallback)?.let { tm.unregisterTelephonyCallback(it) }
            } else {
                @Suppress("DEPRECATION")
                legacyPhoneStateListener?.let { tm.listen(it, PhoneStateListener.LISTEN_NONE) }
            }
        } catch (_: Exception) {}
    }

    private fun requestAppPermissions() {
        val reqs = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            reqs.add(Manifest.permission.POST_NOTIFICATIONS)
            reqs.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            reqs.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            reqs.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        reqs.add(Manifest.permission.RECORD_AUDIO)
        val missing = reqs.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        musicService?.ensureVisualizer()
    }

    override fun onDestroy() {
        unregisterCallStateObserver()
        if (bound) unbindService(conn)
        super.onDestroy()
    }
}
