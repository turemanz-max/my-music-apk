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
import android.content.ContentValues
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.RingtoneManager
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.JavascriptInterface
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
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
            "alarm", "kakaotalk", "whatsapp", "telegram", "통화", "녹음", "음성",
            "_벨소리", "_ringtone", "onsound_ringtone"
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
        fun savePlaybackCheckpoint(trackId: String, uri: String, title: String, idx: Int, posMs: Int, playing: Boolean) {
            getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE).edit()
                .putString("last_track_id", trackId)
                .putString("last_track_uri", uri)
                .putString("last_track_title", title)
                .putInt("last_track_idx", idx)
                .putInt("last_position_ms", posMs.coerceAtLeast(0))
                .putBoolean("last_was_playing", playing)
                .apply()
        }

        @JavascriptInterface
        fun getPlaybackCheckpoint(): String {
            val prefs = getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
            val svc = musicService
            val obj = JSONObject()
            val idx = if (svc != null && svc.currentIndex >= 0) svc.currentIndex else prefs.getInt("last_track_idx", -1)
            val pos = if (svc != null && svc.getPositionMs() > 0) svc.getPositionMs() else prefs.getInt("last_position_ms", 0)
            obj.put("trackId", prefs.getString("last_track_id", "") ?: "")
            obj.put("uri", prefs.getString("last_track_uri", "") ?: "")
            obj.put("title", prefs.getString("last_track_title", "") ?: "")
            obj.put("index", idx)
            obj.put("positionMs", pos)
            obj.put("playing", svc?.isPlayingState ?: false)
            return obj.toString()
        }

        @JavascriptInterface
        fun canWriteSystemSettings(): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Settings.System.canWrite(this@MainActivity)
            } else true
        }

        @JavascriptInterface
        fun openWriteSettingsPermission() {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun cutAndSaveRingtone(uriStr: String, outTitle: String, startMs: Int, endMs: Int, setAsDefaultRingtone: Boolean): String {
            val resObj = JSONObject()
            var tempFile: File? = null
            var savedUri: Uri? = null
            try {
                if (uriStr.isBlank()) {
                    resObj.put("ok", false)
                    resObj.put("error", "NO_URI")
                    resObj.put("message", "원본 곡 경로(URI)가 없습니다. 자동 스캔 곡으로 다시 시도해 주세요.")
                    return resObj.toString()
                }
                val parsedUri = Uri.parse(uriStr)
                val safeStartMs = startMs.coerceAtLeast(0)
                val safeEndMs = endMs.coerceAtLeast(safeStartMs + 1000)
                val safeStartUs = safeStartMs.toLong() * 1000L
                val safeEndUs = safeEndMs.toLong() * 1000L
                val cleanName = outTitle.filter { ch -> ch !in listOf('/', '\\', ':', '*', '?', '"', '<' , '>', '|') }.trim().ifBlank { "OnSound_Ringtone" }

                tempFile = File(cacheDir, "cut_${System.currentTimeMillis()}.m4a")
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(this@MainActivity, parsedUri, null)
                } catch (e: Exception) {
                    resObj.put("ok", false)
                    resObj.put("error", "SOURCE_OPEN_FAILED")
                    resObj.put("message", "원본 오디오 파일을 열 수 없습니다 (${e.message ?: "접근 오류"}).")
                    return resObj.toString()
                }

                var audioTrackIndex = -1
                var audioFormat: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("audio/")) {
                        audioTrackIndex = i
                        audioFormat = fmt
                        break
                    }
                }
                if (audioTrackIndex < 0 || audioFormat == null) {
                    try { extractor.release() } catch (_: Exception) {}
                    resObj.put("ok", false)
                    resObj.put("error", "NO_AUDIO_TRACK")
                    resObj.put("message", "파일에서 오디오 트랙을 찾지 못했습니다.")
                    return resObj.toString()
                }

                val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: ""
                val canDirectMux = mime == MediaFormat.MIMETYPE_AUDIO_AAC || mime == "audio/mp4a-latm"

                if (canDirectMux) {
                    var muxer: MediaMuxer? = null
                    var wroteSamples = 0
                    try {
                        extractor.selectTrack(audioTrackIndex)
                        extractor.seekTo(safeStartUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        val dstTrack = muxer.addTrack(audioFormat)
                        muxer.start()
                        val bufSize = if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(65536)
                        } else 262144
                        val buf = ByteBuffer.allocate(bufSize)
                        val info = MediaCodec.BufferInfo()
                        var basePts = -1L
                        var lastPtsUs = -1L
                        while (true) {
                            val sampleSize = extractor.readSampleData(buf, 0)
                            if (sampleSize < 0) break
                            val pts = extractor.sampleTime
                            if (pts > safeEndUs && wroteSamples > 0) break
                            if (pts >= safeStartUs || (wroteSamples == 0 && pts >= 0L)) {
                                if (basePts < 0) basePts = pts.coerceAtLeast(0L)
                                var relPts = (pts - basePts).coerceAtLeast(0L)
                                if (lastPtsUs >= 0L && relPts <= lastPtsUs) {
                                    relPts = lastPtsUs + 1000L
                                }
                                lastPtsUs = relPts
                                info.offset = 0
                                info.size = sampleSize
                                info.presentationTimeUs = relPts
                                val rawFlags = extractor.sampleFlags
                                info.flags = if ((rawFlags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                muxer.writeSampleData(dstTrack, buf, info)
                                wroteSamples++
                            }
                            extractor.advance()
                        }
                        if (wroteSamples == 0) {
                            resObj.put("ok", false)
                            resObj.put("error", "EMPTY_SEGMENT")
                            resObj.put("message", "선택한 구간에 오디오 데이터가 없습니다. 시작·끝 위치를 다시 지정해 주세요.")
                            return resObj.toString()
                        }
                        muxer.stop()
                    } catch (e: Exception) {
                        resObj.put("ok", false)
                        resObj.put("error", "AAC_MUX_FAILED")
                        resObj.put("message", "AAC 구간 저장 중 오류가 발생했습니다 (${e.message ?: "Muxer 오류"}).")
                        return resObj.toString()
                    } finally {
                        try { muxer?.release() } catch (_: Exception) {}
                        try { extractor.release() } catch (_: Exception) {}
                    }
                } else {
                    var decoder: MediaCodec? = null
                    var encoder: MediaCodec? = null
                    var muxer: MediaMuxer? = null
                    var muxStarted = false
                    var wroteEncSamples = 0
                    try {
                        extractor.selectTrack(audioTrackIndex)
                        extractor.seekTo(safeStartUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        val sampleRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8000, 96000)
                        } else 44100
                        val channels = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                        } else 2

                        decoder = MediaCodec.createDecoderByType(mime).apply {
                            configure(audioFormat, null, null, 0)
                            start()
                        }

                        val encFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                            setInteger(MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                            setInteger(MediaFormat.KEY_BIT_RATE, 128000)
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
                        }
                        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                            configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                            start()
                        }

                        muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        var muxTrack = -1
                        val decInfo = MediaCodec.BufferInfo()
                        val encInfo = MediaCodec.BufferInfo()
                        var extractorDone = false
                        var decoderSentEos = false
                        var decoderDone = false
                        var encoderSentEos = false
                        var encodeDone = false
                        var lastEncPtsUs = -1L
                        var guardLoops = 0
                        val maxGuardLoops = 200000

                        while (!encodeDone && guardLoops < maxGuardLoops) {
                            guardLoops++
                            var progressed = false

                            if (!decoderSentEos) {
                                val inIdx = decoder.dequeueInputBuffer(10000)
                                if (inIdx >= 0) {
                                    val inBuf = decoder.getInputBuffer(inIdx)!!
                                    inBuf.clear()
                                    val sz = if (!extractorDone) extractor.readSampleData(inBuf, 0) else -1
                                    val pts = if (!extractorDone) extractor.sampleTime else -1L
                                    if (sz < 0 || (pts >= 0L && pts > safeEndUs + 500000L)) {
                                        decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                        decoderSentEos = true
                                        extractorDone = true
                                    } else {
                                        decoder.queueInputBuffer(inIdx, 0, sz, pts.coerceAtLeast(0L), 0)
                                        if (!extractor.advance()) {
                                            extractorDone = true
                                        }
                                    }
                                    progressed = true
                                }
                            }

                            if (!decoderDone) {
                                val outIdx = decoder.dequeueOutputBuffer(decInfo, 10000)
                                if (outIdx >= 0) {
                                    val outBuf = decoder.getOutputBuffer(outIdx)
                                    val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                    if (outBuf != null && decInfo.size > 0 && decInfo.presentationTimeUs <= safeEndUs + 250000L) {
                                        var offset = decInfo.offset
                                        val limit = decInfo.offset + decInfo.size
                                        while (offset < limit) {
                                            val encInIdx = encoder.dequeueInputBuffer(10000)
                                            if (encInIdx >= 0) {
                                                val encInBuf = encoder.getInputBuffer(encInIdx)!!
                                                encInBuf.clear()
                                                val chunk = (limit - offset).coerceAtMost(encInBuf.remaining())
                                                val dup = outBuf.duplicate()
                                                dup.position(offset)
                                                dup.limit(offset + chunk)
                                                encInBuf.put(dup)
                                                encoder.queueInputBuffer(encInIdx, 0, chunk, decInfo.presentationTimeUs.coerceAtLeast(0L), 0)
                                                offset += chunk
                                                progressed = true
                                            } else {
                                                break
                                            }
                                        }
                                    }
                                    try { decoder.releaseOutputBuffer(outIdx, false) } catch (_: Exception) {}
                                    if (isEos && !encoderSentEos) {
                                        val encInIdx = encoder.dequeueInputBuffer(20000)
                                        if (encInIdx >= 0) {
                                            encoder.queueInputBuffer(encInIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                            encoderSentEos = true
                                        }
                                    }
                                    if (isEos) decoderDone = true
                                    progressed = true
                                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                    progressed = true
                                }
                            } else if (!encoderSentEos) {
                                val encInIdx = encoder.dequeueInputBuffer(10000)
                                if (encInIdx >= 0) {
                                    encoder.queueInputBuffer(encInIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    encoderSentEos = true
                                    progressed = true
                                }
                            }

                            val encOutIdx = encoder.dequeueOutputBuffer(encInfo, 10000)
                            if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                if (!muxStarted) {
                                    muxTrack = muxer.addTrack(encoder.outputFormat)
                                    muxer.start()
                                    muxStarted = true
                                }
                                progressed = true
                            } else if (encOutIdx >= 0) {
                                val encOutBuf = encoder.getOutputBuffer(encOutIdx)
                                val isCodecCfg = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val isEos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                if (!isCodecCfg && encInfo.size > 0 && muxStarted && encOutBuf != null) {
                                    var outPts = encInfo.presentationTimeUs.coerceAtLeast(0L)
                                    if (lastEncPtsUs >= 0L && outPts <= lastEncPtsUs) {
                                        outPts = lastEncPtsUs + 20000L
                                    }
                                    lastEncPtsUs = outPts
                                    encOutBuf.position(encInfo.offset)
                                    encOutBuf.limit(encInfo.offset + encInfo.size)
                                    val writeInfo = MediaCodec.BufferInfo().apply {
                                        set(encInfo.offset, encInfo.size, outPts, encInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
                                    }
                                    muxer.writeSampleData(muxTrack, encOutBuf, writeInfo)
                                    wroteEncSamples++
                                }
                                try { encoder.releaseOutputBuffer(encOutIdx, false) } catch (_: Exception) {}
                                if (isEos) encodeDone = true
                                progressed = true
                            }

                            if (!progressed && decoderDone && encoderSentEos && wroteEncSamples > 0 && guardLoops > 200) {
                                encodeDone = true
                            }
                        }

                        if (!muxStarted || wroteEncSamples == 0) {
                            resObj.put("ok", false)
                            resObj.put("error", "TRANSCODE_EMPTY")
                            resObj.put("message", "MP3/오디오 구간 변환에 실패했습니다. 다른 구간이나 곡으로 다시 시도해 주세요.")
                            return resObj.toString()
                        }
                        if (muxStarted) {
                            muxer.stop()
                        }
                    } catch (e: Exception) {
                        resObj.put("ok", false)
                        resObj.put("error", "TRANSCODE_FAILED")
                        resObj.put("message", "오디오 변환 중 오류가 발생했습니다 (${e.message ?: "코덱 오류"}).")
                        return resObj.toString()
                    } finally {
                        try { decoder?.stop(); decoder?.release() } catch (_: Exception) {}
                        try { encoder?.stop(); encoder?.release() } catch (_: Exception) {}
                        try { if (muxStarted) muxer?.stop(); muxer?.release() } catch (_: Exception) {}
                        try { extractor.release() } catch (_: Exception) {}
                    }
                }

                if (!tempFile.exists() || tempFile.length() <= 0L) {
                    resObj.put("ok", false)
                    resObj.put("error", "TEMP_FILE_EMPTY")
                    resObj.put("message", "잘라낸 임시 오디오 파일이 비어 있습니다.")
                    return resObj.toString()
                }

                val fileName = "${cleanName}.m4a"
                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Audio.Media.TITLE, cleanName)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                    put(MediaStore.Audio.Media.IS_RINGTONE, true)
                    put(MediaStore.Audio.Media.IS_MUSIC, false)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.Audio.Media.RELATIVE_PATH, if (setAsDefaultRingtone) Environment.DIRECTORY_RINGTONES else Environment.DIRECTORY_MUSIC)
                        put(MediaStore.Audio.Media.IS_PENDING, 1)
                    }
                }
                savedUri = contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                if (savedUri == null) {
                    resObj.put("ok", false)
                    resObj.put("error", "MEDIASTORE_INSERT_FAILED")
                    resObj.put("message", "내장 저장소(Ringtones/Music)에 파일을 등록하지 못했습니다.")
                    return resObj.toString()
                }

                try {
                    contentResolver.openOutputStream(savedUri)?.use { out ->
                        tempFile.inputStream().use { inp -> inp.copyTo(out) }
                    } ?: throw IllegalStateException("출력 스트림을 열 수 없습니다.")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val doneVals = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
                        contentResolver.update(savedUri, doneVals, null, null)
                    }
                } catch (e: Exception) {
                    try { contentResolver.delete(savedUri, null, null) } catch (_: Exception) {}
                    resObj.put("ok", false)
                    resObj.put("error", "FILE_WRITE_FAILED")
                    resObj.put("message", "파일 쓰기 중 오류가 발생했습니다 (${e.message ?: "저장소 오류"}).")
                    return resObj.toString()
                }

                if (setAsDefaultRingtone) {
                    val canWrite = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.System.canWrite(this@MainActivity) else true
                    if (canWrite) {
                        try {
                            RingtoneManager.setActualDefaultRingtoneUri(this@MainActivity, RingtoneManager.TYPE_RINGTONE, savedUri)
                            resObj.put("ringtoneSet", true)
                        } catch (e: Exception) {
                            resObj.put("ringtoneSet", false)
                            resObj.put("error", "RINGTONE_APPLY_FAILED")
                            resObj.put("message", "파일은 '${fileName}'으로 저장되었으나 기본 벨소리 지정에 실패했습니다 (${e.message ?: "시스템 벨소리 오류"}).")
                            resObj.put("ok", true)
                            resObj.put("savedUri", savedUri.toString())
                            resObj.put("fileName", fileName)
                            return resObj.toString()
                        }
                    } else {
                        resObj.put("ringtoneSet", false)
                        resObj.put("needPermission", true)
                        resObj.put("message", "파일은 '${fileName}'으로 저장되었습니다. 기본 벨소리 지정을 위해 '시스템 설정 변경' 권한을 허용해 주세요.")
                    }
                }

                resObj.put("ok", true)
                resObj.put("savedUri", savedUri.toString())
                resObj.put("fileName", fileName)
            } catch (e: Exception) {
                resObj.put("ok", false)
                resObj.put("error", "CUT_ERROR")
                resObj.put("message", "벨소리 저장 중 예기치 못한 오류가 발생했습니다 (${e.message ?: "알 수 없는 오류"}).")
            } finally {
                try { tempFile?.delete() } catch (_: Exception) {}
            }
            return resObj.toString()
        }

        @JavascriptInterface
        fun isCallActive(): Boolean {
            return (musicService?.isCallActiveInService == true) || this@MainActivity.isCallActiveNow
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
