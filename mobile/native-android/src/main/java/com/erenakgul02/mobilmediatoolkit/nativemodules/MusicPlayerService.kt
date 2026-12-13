package com.erenakgul02.mobilmediatoolkit.nativemodules

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.media.AudioManager
import android.media.AudioFocusRequest
import android.media.AudioRouting
import android.media.AudioAttributes
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.browse.MediaBrowser
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.service.media.MediaBrowserService
import android.util.Log
import android.util.LruCache
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.modules.core.DeviceEventManagerModule
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.random.Random

data class PlaylistTrack(
    val id: String,
    val title: String,
    val uploader: String,
    val filePath: String,
    val filename: String,
    val thumbnail: String = ""
)

class MusicPlayerService : MediaBrowserService() {

    companion object {
        private const val TAG = "MusicPlayerService"

        // Android Auto kütüphane ağacı
        private const val ROOT_ID = "mt_root"
        private const val SONGS_ID = "mt_songs"
        private const val VIDEOS_ID = "mt_videos"
        private const val PLAYLISTS_ID = "mt_playlists"
        private const val PLAYLIST_PREFIX = "mt_pl:" // + çalma listesi kimliği ('|' içermez)
        private const val RECENT_ID = "mt_recent"
        private const val RESUME_MEDIA_ID = "mt_resume"
        private const val SHUFFLE_PREFIX = "mt_shuffle|"
        private const val ITEM_PREFIX = "mt_item|"
        private const val CUSTOM_SHUFFLE = "mt.custom.shuffle"
        private const val CUSTOM_REPEAT = "mt.custom.repeat"
        private const val CUSTOM_REWIND = "mt.custom.rewind10"
        private const val CUSTOM_FORWARD = "mt.custom.forward10"
        private const val CUSTOM_FX = "mt.custom.fx"
        private const val SEEK_STEP_MS = 10_000
        private const val MAX_QUEUE = 100
        private const val MAX_SAVED_QUEUE = 300
        private const val CAR_PREFS = "MediaToolkitCarPrefs"
        private const val KEY_PLAYLISTS = "playlists"
        private const val KEY_LAST_QUEUE = "last_queue"
        private const val KEY_LAST_INDEX = "last_index"
        private val FX_LABELS = mapOf(
            "NORMAL" to "Normal", "BASS" to "Bas", "TREBLE" to "Tiz",
            "VOCAL" to "Vokal", "PARTY" to "Parti", "LOUD" to "Yüksek",
        )
        private val TRUSTED_BROWSERS = setOf(
            "com.google.android.projection.gearhead", // Android Auto
            "com.google.android.carassistant",
            "com.google.android.googlequicksearchbox",
        )
        private val browseExecutor = Executors.newSingleThreadExecutor()
        const val CHANNEL_ID = "MediaToolkit_Music_Channel"
        const val NOTIFICATION_ID = 4042
        private const val RESUME_PREFS_NAME = "MediaToolkitResumePrefs"

        const val ACTION_PLAY_PAUSE = "com.erenakgul02.mobilmediatoolkit.ACTION_PLAY_PAUSE"
        const val ACTION_NEXT = "com.erenakgul02.mobilmediatoolkit.ACTION_NEXT"
        const val ACTION_PREV = "com.erenakgul02.mobilmediatoolkit.ACTION_PREV"
        const val ACTION_STOP = "com.erenakgul02.mobilmediatoolkit.ACTION_STOP"

        @Volatile
        var reactContextRef: ReactApplicationContext? = null

        @Volatile
        private var instance: MusicPlayerService? = null

        private val playlist = mutableListOf<PlaylistTrack>()
        private var currentIndex: Int = -1
        private var isPlayingState: Boolean = false
        private var currentPositionMs: Int = 0
        private var currentDurationMs: Int = 0

        // Karışık Çal (Shuffle) & Tekrarla (Repeat: "OFF", "ALL", "ONE")
        @Volatile
        private var shuffleEnabled: Boolean = false

        @Volatile
        private var repeatMode: String = "OFF"

        // Uyku Zamanlayıcısı (Sleep Timer)
        @Volatile
        private var sleepTimerEndTimeMs: Long = 0L

        @Volatile
        private var sleepStopAtEndOfTrack: Boolean = false

        // Oynatma Hızı & Ses Profili (Equalizer / BassBoost / LoudnessEnhancer)
        @Volatile
        private var playbackSpeed: Float = 1.0f

        @Volatile
        private var audioPreset: String = "NORMAL" // "NORMAL" | "BASS" | "VOCAL" | "LOUD"

        private val bitmapCache = object : LruCache<String, Bitmap>(16) {}
        private val artExecutor = Executors.newSingleThreadExecutor()

        @Synchronized
        fun startPlayback(context: Context, tracks: List<PlaylistTrack>, startIndex: Int) {
            playlist.clear()
            playlist.addAll(tracks)
            currentIndex = startIndex.coerceIn(0, (tracks.size - 1).coerceAtLeast(0))

            val intent = Intent(context, MusicPlayerService::class.java).apply {
                action = "START_TRACK"
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun sendCommand(context: Context, actionName: String) {
            val svc = instance
            if (svc != null) {
                svc.handleAction(actionName)
            } else if (playlist.isNotEmpty()) {
                val intent = Intent(context, MusicPlayerService::class.java).apply {
                    action = actionName
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        private const val KEY_DARK_THEME = "dark_theme"

        // Uygulamanın teması: gece = turuncu vurgu, gündüz = yeşil vurgu.
        @Volatile
        private var carDarkTheme: Boolean = true

        /** Uygulamada tema değişince araç ekranındaki kapak ve düğme renklerini günceller. */
        fun syncCarTheme(context: Context, isDark: Boolean) {
            context.getSharedPreferences(CAR_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_DARK_THEME, isDark).apply()
            if (carDarkTheme == isDark) return
            carDarkTheme = isDark
            instance?.let { svc -> svc.mainHandler.post { svc.refreshCarTheme() } }
        }

        /** JS tarafındaki çalma listelerinin özetini saklar; araç kütüphanesi buradan okur. */
        fun syncCarPlaylists(context: Context, json: String) {
            val valid = runCatching { org.json.JSONArray(json) }.isSuccess
            if (!valid) return
            context.getSharedPreferences(CAR_PREFS, Context.MODE_PRIVATE).edit().putString(KEY_PLAYLISTS, json).apply()
            instance?.let { svc -> svc.mainHandler.post { runCatching { svc.notifyChildrenChanged(PLAYLISTS_ID) } } }
        }

        fun pauseIfPlaying() {
            val svc = instance ?: return
            svc.mainHandler.post { svc.pausePlayback() }
        }

        fun seekToPosition(posMs: Int) {
            instance?.seekToInternal(posMs)
        }

        fun toggleShuffleMode(): Boolean {
            shuffleEnabled = !shuffleEnabled
            emitStateToRN()
            return shuffleEnabled
        }

        fun cycleRepeatModeState(): String {
            repeatMode = when (repeatMode) {
                "OFF" -> "ALL"
                "ALL" -> "ONE"
                else -> "OFF"
            }
            emitStateToRN()
            return repeatMode
        }

        fun setSleepTimerState(minutes: Int, stopAtTrackEnd: Boolean) {
            if (stopAtTrackEnd) {
                sleepStopAtEndOfTrack = true
                sleepTimerEndTimeMs = 0L
            } else if (minutes > 0) {
                sleepStopAtEndOfTrack = false
                sleepTimerEndTimeMs = System.currentTimeMillis() + minutes * 60_000L
            } else {
                sleepStopAtEndOfTrack = false
                sleepTimerEndTimeMs = 0L
            }
            emitStateToRN()
        }

        fun setPlaybackSpeedState(speed: Float) {
            playbackSpeed = speed.coerceIn(0.5f, 2.0f)
            instance?.applyPlaybackSpeedInternal()
            emitStateToRN()
        }

        fun setAudioPresetState(preset: String) {
            audioPreset = AudioFxEngine.normalize(preset)
            instance?.applyAudioPresetInternal()
            emitStateToRN()
        }

        fun getCurrentStateMap() = Arguments.createMap().apply {
            val track = playlist.getOrNull(currentIndex)
            putBoolean("isActive", track != null && instance != null)
            putBoolean("isPlaying", isPlayingState)
            putInt("currentIndex", currentIndex)
            putInt("playlistCount", playlist.size)
            putDouble("positionMs", currentPositionMs.toDouble())
            putDouble("durationMs", currentDurationMs.toDouble())
            putBoolean("shuffleEnabled", shuffleEnabled)
            putString("repeatMode", repeatMode)
            putDouble("playbackSpeed", playbackSpeed.toDouble())
            putString("audioPreset", audioPreset)
            putBoolean("sleepStopAtEndOfTrack", sleepStopAtEndOfTrack)

            val remainingSec = if (sleepTimerEndTimeMs > 0L) {
                ((sleepTimerEndTimeMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L).toInt()
            } else 0
            putInt("sleepTimerRemainingSec", remainingSec)

            if (track != null) {
                putString("id", track.id)
                putString("title", track.title)
                putString("uploader", track.uploader)
                putString("filename", track.filename)
                putString("filePath", track.filePath)
                putString("thumbnail", track.thumbnail)
            }
        }

        private fun emitStateToRN() {
            val ctx = reactContextRef ?: return
            try {
                val map = getCurrentStateMap()
                ctx.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                    .emit("onMusicPlayerStateChanged", map)
            } catch (_: Exception) {
            }
        }

        fun createVinylRecordBitmap(source: Bitmap?): Bitmap {
            val size = 320
            val center = size / 2f
            val outerRadius = size / 2f - 4f
            val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)

            // 1. Dış Siyah Plak Gövdesi
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#181818")
            canvas.drawCircle(center, center, outerRadius, paint)

            // 2. İnce Plak İzleri (Grooves)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f
            paint.color = Color.parseColor("#242424")
            canvas.drawCircle(center, center, outerRadius - 10f, paint)
            canvas.drawCircle(center, center, outerRadius - 20f, paint)
            paint.color = Color.parseColor("#343434")
            canvas.drawCircle(center, center, outerRadius - 28f, paint)

            // 3. İç Kapak Resmi (Yuvarlak Kesim - Plak Etiketi)
            val coverRadius = outerRadius * 0.72f
            if (source != null && !source.isRecycled) {
                val shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                val matrix = Matrix()
                val minDim = min(source.width, source.height).toFloat().coerceAtLeast(1f)
                val scale = (coverRadius * 2f) / minDim
                matrix.setScale(scale, scale)
                matrix.postTranslate(
                    center - (source.width * scale) / 2f,
                    center - (source.height * scale) / 2f
                )
                shader.setLocalMatrix(matrix)

                val coverPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.shader = shader
                    style = Paint.Style.FILL
                }
                canvas.drawCircle(center, center, coverRadius, coverPaint)
            } else {
                paint.style = Paint.Style.FILL
                paint.color = Color.parseColor("#FF9B45")
                canvas.drawCircle(center, center, coverRadius, paint)
            }

            // 4. Kapak Etrafı İnce Mor/İndigo Halka
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            paint.color = Color.parseColor("#FF9B45")
            canvas.drawCircle(center, center, coverRadius, paint)

            // 5. Plak Merkez Göbek Halkası ve Deliği
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#181818")
            canvas.drawCircle(center, center, 22f, paint)

            paint.color = Color.parseColor("#E5E7EB")
            canvas.drawCircle(center, center, 9f, paint)

            return output
        }
    }

    private var mediaPlayer: MediaPlayer? = null
    private var mediaSession: MediaSession? = null
    private val audioFx = AudioFxEngine()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val mediaAudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private var hasAudioFocus = false
    private var resumeOnFocusGain = false
    private var focusRegistered = false
    private var playerPrepared = false
    private var playWhenPrepared = false
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (!focusRegistered) return@OnAudioFocusChangeListener
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (focusRegistered) {
                    hasAudioFocus = true
                    mediaPlayer?.setVolume(1f, 1f)
                    if (resumeOnFocusGain) {
                        resumeOnFocusGain = false
                        mediaPlayer?.let { startWithAudioFocus(it) }
                        publishPlaybackState()
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                pausePlayback()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                val shouldResume = isPlayingState || resumeOnFocusGain
                pausePlayback(releaseFocus = false)
                hasAudioFocus = false
                resumeOnFocusGain = shouldResume
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> mediaPlayer?.setVolume(0.2f, 0.2f)
        }
    }
    private val focusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(mediaAudioAttributes)
            .setOnAudioFocusChangeListener(focusListener, mainHandler).build()
    }
    private val noisyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pausePlayback()
        }
    }
    private val routingListener = AudioRouting.OnRoutingChangedListener { router ->
        if (router === mediaPlayer && playerPrepared) {
            Log.d(TAG, "Media output changed: ${router.routedDevice?.type}")
            releaseAudioEffects()
            if (audioPreset != "NORMAL") applyAudioPresetInternal()
        }
    }

    private fun publishPlaybackState() {
        updateMediaSessionPlaybackState()
        playlist.getOrNull(currentIndex)?.let { startOrUpdateForegroundNotification(it) }
        emitStateToRN()
    }

    @Suppress("DEPRECATION")
    private fun startWithAudioFocus(player: MediaPlayer): Boolean {
        if (!playerPrepared) return false
        // Android 15+ requires a foreground service before background focus requests.
        playlist.getOrNull(currentIndex)?.let { startOrUpdateForegroundNotification(it) }
        val granted = hasAudioFocus || try {
            focusRegistered = true
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) audioManager.requestAudioFocus(focusRequest)
                else audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (e: Exception) {
            Log.w(TAG, "Audio focus request failed", e)
            false
        }
        hasAudioFocus = granted
        resumeOnFocusGain = false
        if (!granted) {
            isPlayingState = false
            abandonAudioFocus()
            publishPlaybackState()
            android.widget.Toast.makeText(this, "Ses başka bir uygulamada kullanılıyor. Tekrar oynatmayı deneyin.", android.widget.Toast.LENGTH_SHORT).show()
            return false
        }
        player.setVolume(1f, 1f)
        player.start()
        isPlayingState = true
        return true
    }

    @Suppress("DEPRECATION")
    private fun abandonAudioFocus() {
        resumeOnFocusGain = false
        hasAudioFocus = false
        if (!focusRegistered) return
        focusRegistered = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) audioManager.abandonAudioFocusRequest(focusRequest)
        else audioManager.abandonAudioFocus(focusListener)
    }

    private fun pausePlayback(releaseFocus: Boolean = true) {
        playWhenPrepared = false
        resumeOnFocusGain = false
        if (playerPrepared) runCatching {
            mediaPlayer?.let { player ->
                currentPositionMs = player.currentPosition
                player.pause()
                player.setVolume(1f, 1f)
                saveCurrentTrackResumePosition()
            }
        }
        isPlayingState = false
        if (releaseFocus) abandonAudioFocus()
        publishPlaybackState()
    }

    private var currentVinylBitmap: Bitmap? = null
    private var currentCoverBitmap: Bitmap? = null
    private var currentArtUri: Uri? = null
    private var resumeSaveCounter: Int = 0

    private val progressRunnable = object : Runnable {
        override fun run() {
            // Uyku zamanlayıcısı süresi dolduysa oynatıcıyı otomatik kapat
            if (sleepTimerEndTimeMs > 0L && System.currentTimeMillis() >= sleepTimerEndTimeMs) {
                sleepTimerEndTimeMs = 0L
                sleepStopAtEndOfTrack = false
                stopPlayerAndService()
                return
            }

            val mp = mediaPlayer
            if (mp != null && isPlayingState) {
                try {
                    currentPositionMs = mp.currentPosition
                    currentDurationMs = mp.duration.coerceAtLeast(0)
                    resumeSaveCounter++
                    if (resumeSaveCounter % 4 == 0) {
                        saveCurrentTrackResumePosition()
                    }
                    updateMediaSessionPlaybackState()
                    emitStateToRN()
                } catch (_: Exception) {
                }
            } else if (sleepTimerEndTimeMs > 0L) {
                emitStateToRN()
            }
            mainHandler.postDelayed(this, 800L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        carDarkTheme = getSharedPreferences(CAR_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DARK_THEME, carDarkTheme)
        createNotificationChannel()
        initMediaSession()
        androidx.core.content.ContextCompat.registerReceiver(this, noisyReceiver,
            android.content.IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        mainHandler.post(progressRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "START_TRACK" -> playCurrentTrack()
            ACTION_PLAY_PAUSE -> togglePlayPause()
            ACTION_NEXT -> skipToNext()
            ACTION_PREV -> skipToPrevious()
            ACTION_STOP -> stopPlayerAndService()
        }
        return START_NOT_STICKY
    }

    // ---- Android Auto kütüphanesi (MediaBrowserService) ----

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): MediaBrowserService.BrowserRoot? {
        val trusted = clientPackageName == packageName || clientPackageName in TRUSTED_BROWSERS ||
            clientUid == Process.SYSTEM_UID || clientUid == Process.myUid()
        if (!trusted) return null
        // Sistem "son çalınanı" soruyorsa (araç açılışı, kaldığı yerden devam kartı) son şarkıyı ver.
        if (rootHints?.getBoolean(MediaBrowserService.BrowserRoot.EXTRA_RECENT) == true) {
            if (getSharedPreferences(CAR_PREFS, Context.MODE_PRIVATE).getString(KEY_LAST_QUEUE, null) == null) return null
            return MediaBrowserService.BrowserRoot(RECENT_ID, Bundle().apply {
                putBoolean(MediaBrowserService.BrowserRoot.EXTRA_RECENT, true)
            })
        }
        val extras = Bundle().apply {
            putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
            putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
            putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 1) // liste
            putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 1)  // liste
        }
        return MediaBrowserService.BrowserRoot(ROOT_ID, extras)
    }

    override fun onLoadChildren(parentId: String, result: MediaBrowserService.Result<MutableList<MediaBrowser.MediaItem>>) {
        if (parentId == ROOT_ID) {
            // Kök öğeleri araç ekranında üstteki sekmeler olur (en fazla 4).
            result.sendResult(mutableListOf(
                browsable(SONGS_ID, "Şarkılarım", "İndirilen şarkılar"),
                browsable(PLAYLISTS_ID, "Çalma listelerim", "Uygulamada oluşturdukların"),
                browsable(VIDEOS_ID, "Videolar", "Araçta ses olarak çalar"),
            ))
            return
        }
        val known = parentId == SONGS_ID || parentId == VIDEOS_ID || parentId == PLAYLISTS_ID ||
            parentId == RECENT_ID || parentId.startsWith(PLAYLIST_PREFIX)
        if (!known) { result.sendResult(mutableListOf()); return }
        result.detach()
        browseExecutor.execute {
            val items = runCatching {
                when (parentId) {
                    PLAYLISTS_ID -> buildPlaylistFolders()
                    RECENT_ID -> buildRecent()
                    else -> buildChildren(parentId)
                }
            }.getOrElse {
                Log.w(TAG, "Araç kütüphanesi okunamadı: ${it.message}")
                mutableListOf()
            }
            mainHandler.post { runCatching { result.sendResult(items) } }
        }
    }

    override fun onSearch(query: String, extras: Bundle?, result: MediaBrowserService.Result<MutableList<MediaBrowser.MediaItem>>) {
        result.detach()
        browseExecutor.execute {
            val items = runCatching {
                searchMedia(query).take(50).map { playableItem(if (it.isVideo) VIDEOS_ID else SONGS_ID, it, ensureArt = false) }.toMutableList()
            }.getOrElse { mutableListOf() }
            mainHandler.post { runCatching { result.sendResult(items) } }
        }
    }

    private fun browsable(id: String, title: String, subtitle: String, icon: Uri? = null) = MediaBrowser.MediaItem(
        MediaDescription.Builder().setMediaId(id).setTitle(title).setSubtitle(subtitle).setIconUri(icon).build(),
        MediaBrowser.MediaItem.FLAG_BROWSABLE
    )

    private fun playableItem(category: String, item: CarMediaItem, ensureArt: Boolean): MediaBrowser.MediaItem {
        var uri = CarArtwork.uri(this, item.artKey)
        if (uri == null && ensureArt) {
            CarArtwork.extractFromMedia(this, item.file, item.artKey)
            uri = CarArtwork.uri(this, item.artKey)
        }
        val subtitle = listOf(item.artist, CarMediaLibrary.formatDuration(item.durationMs)).filter { it.isNotBlank() }.joinToString(" · ")
        return MediaBrowser.MediaItem(
            MediaDescription.Builder()
                .setMediaId("$ITEM_PREFIX$category|${item.file.absolutePath}")
                .setTitle(item.title)
                .setSubtitle(subtitle)
                .setIconUri(uri)
                .build(),
            MediaBrowser.MediaItem.FLAG_PLAYABLE
        )
    }

    private fun mediaFor(category: String): List<CarMediaItem> = when {
        category == VIDEOS_ID -> CarMediaLibrary.videos()
        category.startsWith(PLAYLIST_PREFIX) -> playlistMedia(category.removePrefix(PLAYLIST_PREFIX))
        else -> CarMediaLibrary.songs()
    }

    private fun buildChildren(parentId: String): MutableList<MediaBrowser.MediaItem> {
        val media = mediaFor(parentId)
        val noun = if (parentId == VIDEOS_ID) "video" else "şarkı"
        val list = mutableListOf<MediaBrowser.MediaItem>()
        if (media.size > 1) {
            list += MediaBrowser.MediaItem(
                MediaDescription.Builder()
                    .setMediaId(SHUFFLE_PREFIX + parentId)
                    .setTitle("Karışık çal")
                    .setSubtitle("${media.size} $noun")
                    .setIconUri(Uri.parse("android.resource://$packageName/${drawableId(themedIcon("mt_car_shuffle_on"), android.R.drawable.ic_menu_rotate)}"))
                    .build(),
                MediaBrowser.MediaItem.FLAG_PLAYABLE
            )
        }
        // Kapağı olmayanlar için kapak üret (ilk açılışta yavaşlamasın diye sınırlı sayıda).
        var generated = 0
        for (item in media) {
            val makeArt = generated < 24 && CarArtwork.uri(this, item.artKey) == null
            if (makeArt) generated++
            list += playableItem(parentId, item, ensureArt = makeArt)
        }
        return list
    }

    private data class CarPlaylist(val id: String, val name: String, val files: List<String>)

    private fun savedPlaylists(): List<CarPlaylist> {
        val raw = getSharedPreferences(CAR_PREFS, Context.MODE_PRIVATE).getString(KEY_PLAYLISTS, null) ?: return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotBlank() && !it.contains('|') } ?: return@mapNotNull null
                val names = o.optJSONArray("trackFilenames")
                val files = if (names == null) emptyList() else (0 until names.length()).map { names.optString(it) }.filter { it.isNotBlank() }
                CarPlaylist(id, o.optString("name").ifBlank { "Çalma listesi" }, files)
            }
        }.getOrDefault(emptyList())
    }

    private fun playlistMedia(id: String): List<CarMediaItem> {
        val pl = savedPlaylists().firstOrNull { it.id == id } ?: return emptyList()
        val byName = CarMediaLibrary.all().associateBy { it.file.name.lowercase() }
        return pl.files.mapNotNull { byName[File(it).name.lowercase()] }
    }

    private fun buildPlaylistFolders(): MutableList<MediaBrowser.MediaItem> {
        val playlists = savedPlaylists()
        if (playlists.isEmpty()) {
            return mutableListOf(MediaBrowser.MediaItem(
                MediaDescription.Builder().setMediaId("mt_empty")
                    .setTitle("Henüz çalma listesi yok")
                    .setSubtitle("Telefondaki uygulamadan oluşturabilirsin").build(),
                MediaBrowser.MediaItem.FLAG_BROWSABLE
            ))
        }
        val byName = CarMediaLibrary.all().associateBy { it.file.name.lowercase() }
        return playlists.map { pl ->
            val media = pl.files.mapNotNull { byName[File(it).name.lowercase()] }
            browsable(PLAYLIST_PREFIX + pl.id, pl.name, "${media.size} şarkı",
                media.firstNotNullOfOrNull { CarArtwork.uri(this, it.artKey) })
        }.toMutableList()
    }

    private fun buildRecent(): MutableList<MediaBrowser.MediaItem> {
        val (tracks, index) = loadSavedQueue()
        val track = tracks.getOrNull(index) ?: return mutableListOf()
        return mutableListOf(MediaBrowser.MediaItem(
            MediaDescription.Builder()
                .setMediaId(RESUME_MEDIA_ID)
                .setTitle(track.title)
                .setSubtitle(track.uploader.ifEmpty { "Media Toolkit" })
                .setIconUri(CarArtwork.uri(this, CarArtwork.keyFor(File(track.filePath).name)))
                .build(),
            MediaBrowser.MediaItem.FLAG_PLAYABLE
        ))
    }

    private fun playFromCarMediaId(mediaId: String) {
        if (mediaId == RESUME_MEDIA_ID) { resumeLastSession(); return }
        browseExecutor.execute {
            val (category, path, shuffle) = when {
                mediaId.startsWith(SHUFFLE_PREFIX) -> Triple(mediaId.removePrefix(SHUFFLE_PREFIX), null, true)
                mediaId.startsWith(ITEM_PREFIX) -> {
                    val rest = mediaId.removePrefix(ITEM_PREFIX)
                    Triple(rest.substringBefore('|'), rest.substringAfter('|'), false)
                }
                else -> return@execute
            }
            val media = mediaFor(category)
            if (media.isEmpty()) return@execute
            val start = if (shuffle) Random.nextInt(media.size)
                else media.indexOfFirst { it.file.absolutePath == path }.coerceAtLeast(0)
            playCarMedia(media, start, shuffle)
        }
    }

    /** browseExecutor üzerinden çağrılır; oynatmayı ana iş parçacığında başlatır. */
    private fun playCarMedia(media: List<CarMediaItem>, start: Int, shuffle: Boolean) {
        mainHandler.post {
            if (shuffle) shuffleEnabled = true
            VideoPlayerActivity.closeActive()
            CarVideoController.stopActive()
            runCatching { startPlayback(this, media.map { it.toTrack() }, start) }
                .onFailure { Log.w(TAG, "Araçtan oynatma başlatılamadı: ${it.message}") }
        }
    }

    // ---- Sesli komut ("Media Toolkit'te ... çal") ----

    private fun normalizeForSearch(text: String): String = text.lowercase(java.util.Locale.forLanguageTag("tr"))
        .replace('ç', 'c').replace('ğ', 'g').replace('ı', 'i').replace('ö', 'o').replace('ş', 's').replace('ü', 'u')
        .replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun searchMedia(query: String): List<CarMediaItem> {
        val words = normalizeForSearch(query).split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        return CarMediaLibrary.all().filter { item ->
            val hay = normalizeForSearch("${item.title} ${item.artist} ${item.file.nameWithoutExtension}")
            words.all { hay.contains(it) }
        }.sortedBy { it.isVideo } // önce şarkılar
    }

    private fun playFromSearch(query: String?) {
        val q = query?.trim().orEmpty()
        if (q.isEmpty()) {
            // "Media Toolkit'i çal" → kaldığı yerden devam, yoksa tüm şarkıları karışık.
            if (loadSavedQueue().first.isNotEmpty()) { resumeLastSession(); return }
            browseExecutor.execute {
                val songs = CarMediaLibrary.songs()
                if (songs.isNotEmpty()) playCarMedia(songs, Random.nextInt(songs.size), shuffle = true)
            }
            return
        }
        browseExecutor.execute {
            val normalized = normalizeForSearch(q)
            val lists = savedPlaylists()
            val matchedList = lists.firstOrNull { normalizeForSearch(it.name) == normalized }
                ?: lists.firstOrNull { normalizeForSearch(it.name).contains(normalized) }
            val playlistItems = matchedList?.let { playlistMedia(it.id) }.orEmpty()
            when {
                playlistItems.isNotEmpty() -> playCarMedia(playlistItems, 0, shuffle = false)
                else -> {
                    val matches = searchMedia(q)
                    if (matches.isNotEmpty()) playCarMedia(matches, 0, shuffle = false)
                    else mainHandler.post { showSearchError("\"$q\" bulunamadı") }
                }
            }
        }
    }

    private fun showSearchError(message: String) {
        mediaSession?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_FROM_SEARCH or PlaybackState.ACTION_PLAY_FROM_MEDIA_ID)
                .setState(PlaybackState.STATE_ERROR, 0L, 0f)
                .setErrorMessage(message)
                .build()
        )
        // Birkaç saniye sonra normal duruma dön.
        mainHandler.postDelayed({ updateMediaSessionPlaybackState() }, 4000L)
    }

    // ---- Kaldığı yerden devam ----

    private fun saveQueueForResume() {
        if (playlist.isEmpty() || currentIndex !in playlist.indices) return
        if (playlist[currentIndex].id.startsWith("preview_")) return
        val from = (currentIndex - MAX_SAVED_QUEUE / 2).coerceAtLeast(0)
        val to = (from + MAX_SAVED_QUEUE).coerceAtMost(playlist.size)
        val arr = org.json.JSONArray()
        for (i in from until to) {
            val t = playlist[i]
            arr.put(org.json.JSONObject().apply {
                put("id", t.id); put("title", t.title); put("uploader", t.uploader)
                put("filePath", t.filePath); put("filename", t.filename); put("thumbnail", t.thumbnail)
            })
        }
        runCatching {
            getSharedPreferences(CAR_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_LAST_QUEUE, arr.toString())
                .putInt(KEY_LAST_INDEX, currentIndex - from)
                .apply()
        }
    }

    private fun loadSavedQueue(): Pair<List<PlaylistTrack>, Int> {
        val prefs = getSharedPreferences(CAR_PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_LAST_QUEUE, null) ?: return emptyList<PlaylistTrack>() to -1
        return runCatching {
            val arr = org.json.JSONArray(raw)
            val savedIndex = prefs.getInt(KEY_LAST_INDEX, 0)
            val tracks = mutableListOf<PlaylistTrack>()
            var index = 0
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val path = o.optString("filePath").removePrefix("file://")
                if (path.isBlank() || !File(path).exists()) continue
                if (i == savedIndex) index = tracks.size
                tracks += PlaylistTrack(
                    id = o.optString("id"), title = o.optString("title"), uploader = o.optString("uploader"),
                    filePath = path, filename = o.optString("filename"), thumbnail = o.optString("thumbnail"),
                )
            }
            tracks.toList() to index.coerceIn(0, (tracks.size - 1).coerceAtLeast(0))
        }.getOrDefault(emptyList<PlaylistTrack>() to -1)
    }

    /** Son çalınan sırayı ve şarkıyı geri yükler; şarkı kaydedilen saniyeden devam eder. */
    private fun resumeLastSession() {
        val (tracks, index) = loadSavedQueue()
        if (tracks.isEmpty()) return
        VideoPlayerActivity.closeActive()
        CarVideoController.stopActive()
        runCatching { startPlayback(this, tracks, index) }
            .onFailure { Log.w(TAG, "Kaldığı yerden devam edilemedi: ${it.message}") }
    }

    private fun updateQueue() {
        val session = mediaSession ?: return
        if (playlist.isEmpty()) { session.setQueue(null); return }
        val from = (currentIndex - MAX_QUEUE / 2).coerceAtLeast(0)
        val to = (from + MAX_QUEUE).coerceAtMost(playlist.size)
        val queue = (from until to).map { index ->
            val track = playlist[index]
            MediaSession.QueueItem(
                MediaDescription.Builder()
                    .setMediaId(track.id)
                    .setTitle(track.title)
                    .setSubtitle(track.uploader.ifEmpty { "Media Toolkit" })
                    .setIconUri(CarArtwork.uri(this, CarArtwork.keyFor(File(track.filePath).name)))
                    .build(),
                index.toLong()
            )
        }
        session.setQueue(queue)
        session.setQueueTitle("Çalma sırası")
    }

    // Uygulama "Son kullanılanlar" ekranından kaydırılıp kapatıldığında
    // müziği durdur ve oynatma bildirimini tamamen kaldır.
    override fun onTaskRemoved(rootIntent: Intent?) {
        // Sadece PiP video penceresi kapatıldıysa (ayrı görev) müziğe dokunma.
        val removedClass = rootIntent?.component?.className.orEmpty()
        if (removedClass.endsWith("VideoPlayerActivity")) {
            super.onTaskRemoved(rootIntent)
            return
        }
        mainHandler.removeCallbacksAndMessages(null)
        stopPlayerAndService()
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        saveCurrentTrackResumePosition()
        mainHandler.removeCallbacksAndMessages(null)
        abandonAudioFocus()
        runCatching { unregisterReceiver(noisyReceiver) }
        releaseMediaPlayer()
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Exception) {}
        mediaSession = null
        isPlayingState = false
        instance = null
        emitStateToRN()
        super.onDestroy()
    }

    fun handleAction(action: String) {
        mainHandler.post {
            when (action) {
                ACTION_PLAY_PAUSE -> togglePlayPause()
                ACTION_NEXT -> skipToNext()
                ACTION_PREV -> skipToPrevious()
                ACTION_STOP -> stopPlayerAndService()
            }
        }
    }

    fun seekToInternal(posMs: Int) {
        mainHandler.post {
            try {
                val mp = mediaPlayer ?: return@post
                val target = posMs.coerceIn(0, currentDurationMs.coerceAtLeast(0))
                mp.seekTo(target)
                currentPositionMs = target
                saveCurrentTrackResumePosition()
                updateMediaSessionPlaybackState()
                emitStateToRN()
            } catch (_: Exception) {}
        }
    }

    private fun saveCurrentTrackResumePosition() {
        val track = playlist.getOrNull(currentIndex) ?: return
        if (track.id.startsWith("preview_")) return
        val key = track.filename.ifBlank { track.id }
        if (key.isBlank()) return
        try {
            val prefs = getSharedPreferences(RESUME_PREFS_NAME, Context.MODE_PRIVATE)
            if (currentPositionMs > 5000 && currentDurationMs > 0 && currentPositionMs < currentDurationMs - 5000) {
                prefs.edit().putInt(key, currentPositionMs).apply()
            } else if (currentDurationMs > 0) {
                prefs.edit().remove(key).apply()
            }
        } catch (_: Exception) {}
    }

    private fun clearTrackResumePosition(track: PlaylistTrack) {
        val key = track.filename.ifBlank { track.id }
        if (key.isBlank()) return
        try {
            val prefs = getSharedPreferences(RESUME_PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().remove(key).apply()
        } catch (_: Exception) {}
    }

    private fun getSavedResumePosition(track: PlaylistTrack, durationMs: Int): Int {
        if (track.id.startsWith("preview_")) return 0
        val key = track.filename.ifBlank { track.id }
        if (key.isBlank()) return 0
        return try {
            val prefs = getSharedPreferences(RESUME_PREFS_NAME, Context.MODE_PRIVATE)
            val saved = prefs.getInt(key, 0)
            if (saved in 5000 until (durationMs - 5000).coerceAtLeast(5001)) saved else 0
        } catch (_: Exception) {
            0
        }
    }

    fun applyPlaybackSpeedInternal() {
        mainHandler.post {
            val mp = mediaPlayer ?: return@post
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    val wasPlaying = mp.isPlaying
                    val params = mp.playbackParams ?: PlaybackParams()
                    params.speed = playbackSpeed
                    mp.playbackParams = params
                    if (!wasPlaying && isPlayingState) {
                        if (hasAudioFocus) mp.start()
                    } else if (!isPlayingState && mp.isPlaying) {
                        mp.pause()
                    }
                    updateMediaSessionPlaybackState()
                } catch (e: Exception) {
                    Log.w(TAG, "Oynatma hızı uygulanamadı: ${e.message}")
                }
            }
        }
    }

    fun applyAudioPresetInternal() {
        mainHandler.post {
            val mp = mediaPlayer ?: return@post
            if (!playerPrepared) return@post
            val ok = try {
                audioFx.apply(mp.audioSessionId, audioPreset)
            } catch (e: Exception) {
                Log.w(TAG, "Ses profili uygulanamadı: ${e.message}")
                false
            }
            if (!ok && audioPreset != "NORMAL") {
                audioPreset = "NORMAL"
                audioFx.release()
                emitStateToRN()
                android.widget.Toast.makeText(this, "Bu cihazda bu ses ayarı desteklenmiyor.", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun releaseAudioEffects() {
        audioFx.release()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Media Toolkit",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "İndirilen şarkıları arka planda oynatma kontrolleri"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun initMediaSession() {
        mediaSession = MediaSession(this, "MediaToolkitMusicSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    // Çalan bir şey yoksa (araç yeni bağlandı, servis yeniden başladı) kaldığı yerden devam et.
                    if (playlist.getOrNull(currentIndex) == null) { resumeLastSession(); return }
                    if (!isPlayingState) togglePlayPause()
                }

                override fun onPause() {
                    pausePlayback()
                }

                override fun onSkipToNext() {
                    skipToNext()
                }

                override fun onSkipToPrevious() {
                    skipToPrevious()
                }

                override fun onSeekTo(pos: Long) {
                    seekToInternal(pos.toInt())
                }

                override fun onStop() {
                    stopPlayerAndService()
                }

                override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
                    if (!mediaId.isNullOrBlank()) playFromCarMediaId(mediaId)
                }

                override fun onSkipToQueueItem(id: Long) {
                    val index = id.toInt()
                    if (index !in playlist.indices || index == currentIndex) return
                    saveCurrentTrackResumePosition()
                    currentIndex = index
                    playCurrentTrack()
                }

                override fun onPlayFromSearch(query: String?, extras: Bundle?) {
                    playFromSearch(query)
                }

                override fun onCustomAction(action: String, extras: Bundle?) {
                    when (action) {
                        CUSTOM_SHUFFLE -> toggleShuffleMode()
                        CUSTOM_REPEAT -> cycleRepeatModeState()
                        CUSTOM_REWIND, CUSTOM_FORWARD -> {
                            val pos = (if (playerPrepared) runCatching { mediaPlayer?.currentPosition }.getOrNull() else null)
                                ?: currentPositionMs
                            seekToInternal(pos + if (action == CUSTOM_FORWARD) SEEK_STEP_MS else -SEEK_STEP_MS)
                            return
                        }
                        CUSTOM_FX -> {
                            val presets = AudioFxEngine.PRESETS
                            val next = presets[(presets.indexOf(audioPreset) + 1).mod(presets.size)]
                            setAudioPresetState(next)
                        }
                        else -> return
                    }
                    updateMediaSessionPlaybackState()
                }
            })
            setPlaybackToLocal(mediaAudioAttributes)
            isActive = true
        }
        mediaSession?.sessionToken?.let { sessionToken = it }
    }

    private fun drawableId(name: String, fallback: Int): Int =
        resources.getIdentifier(name, "drawable", packageName).takeIf { it != 0 } ?: fallback

    private fun defaultVinyl(): Bitmap = bitmapCache.get("__default_vinyl__")
        ?: createVinylRecordBitmap(null).also { bitmapCache.put("__default_vinyl__", it) }

    /** Açık durumdaki düğme simgesi temaya göre seçilir (gündüz: "_day" yeşil sürüm). */
    private fun themedIcon(name: String): String = if (carDarkTheme) name else "${name}_day"

    private fun defaultSquareArt(): Bitmap {
        val dark = carDarkTheme
        val cacheKey = if (dark) "__default_square_night__" else "__default_square_day__"
        bitmapCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }
        // Renkler uygulamanın temasıyla aynı (src/theme.js).
        val background = Color.parseColor(if (dark) "#181818" else "#F5F7F6")
        val accent = Color.parseColor(if (dark) "#FF9B45" else "#176B46")
        val onAccent = Color.parseColor(if (dark) "#16100B" else "#FFFFFF")
        val size = 320
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(background)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        canvas.drawCircle(size / 2f, size / 2f, size * 0.28f, paint)
        paint.color = onAccent
        paint.textSize = size * 0.34f
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText("♪", size / 2f, size / 2f + paint.textSize * 0.35f, paint)
        bitmapCache.put(cacheKey, bmp)
        return bmp
    }

    /** Tema değişince çalan şarkının yer tutucu kapağını, düğmeleri ve listeleri yeniler. */
    private fun refreshCarTheme() {
        playlist.getOrNull(currentIndex)?.let { updateMediaSessionMetadata(it, currentDurationMs.toLong()) }
        updateMediaSessionPlaybackState()
        runCatching {
            notifyChildrenChanged(SONGS_ID)
            notifyChildrenChanged(VIDEOS_ID)
            savedPlaylists().forEach { notifyChildrenChanged(PLAYLIST_PREFIX + it.id) }
        }
    }

    private fun applyArtwork(track: PlaylistTrack, cover: Bitmap?, artUri: Uri?) {
        currentCoverBitmap = cover
        currentArtUri = artUri
        currentVinylBitmap = if (cover != null) {
            val vinylKey = "vinyl:${track.filePath}"
            bitmapCache.get(vinylKey) ?: createVinylRecordBitmap(cover).also { bitmapCache.put(vinylKey, it) }
        } else defaultVinyl()
        updateMediaSessionMetadata(track, currentDurationMs.toLong())
        startOrUpdateForegroundNotification(track)
    }

    /**
     * Kapak sırası: bellekteki kapak → diskteki kapak → YouTube kapağı (indirilip diske kaydedilir)
     * → dosyanın gömülü resmi ya da videodan bir kare. Böylece araçta internet olmasa da kapak görünür.
     */
    private fun loadArtworkForTrack(track: PlaylistTrack) {
        val media = File(track.filePath)
        val key = CarArtwork.keyFor(media.name)
        val memCover = bitmapCache.get("cover:$key")
        if (memCover != null && !memCover.isRecycled) {
            applyArtwork(track, memCover, CarArtwork.uri(this, key))
            return
        }
        applyArtwork(track, null, null)

        val thumbUrl = track.thumbnail.trim()
        artExecutor.execute {
            var file = CarArtwork.existing(this, key)
            if (file == null && thumbUrl.startsWith("https://", ignoreCase = true)) {
                try {
                    val conn = (URL(thumbUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 8000
                        readTimeout = 8000
                        instanceFollowRedirects = true
                    }
                    val rawBmp = try { conn.inputStream.use { BitmapFactory.decodeStream(it) } } finally { conn.disconnect() }
                    if (rawBmp != null) {
                        file = CarArtwork.store(this, key, rawBmp)
                        rawBmp.recycle()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Kapak resmi indirilemedi: ${e.message}")
                }
            }
            if (file == null) file = CarArtwork.extractFromMedia(this, media, key)
            val cover = file?.let { CarArtwork.decode(it, 320) } ?: return@execute
            bitmapCache.put("cover:$key", cover)
            val uri = CarArtwork.uri(this, key)
            mainHandler.post {
                val activeTrack = playlist.getOrNull(currentIndex)
                if (activeTrack != null && activeTrack.id == track.id) {
                    applyArtwork(activeTrack, cover, uri)
                    updateQueue()
                }
            }
        }
    }

    private fun playCurrentTrack() {
        val track = playlist.getOrNull(currentIndex)
        if (track == null) {
            stopPlayerAndService()
            return
        }

        val cleanPath = track.filePath.removePrefix("file://")
        val file = File(cleanPath)
        if (!file.exists()) {
            Log.e(TAG, "Ses dosyası bulunamadı: $cleanPath")
            stopPlayerAndService()
            return
        }

        releaseMediaPlayer()
        playWhenPrepared = true
        loadArtworkForTrack(track)
        updateQueue()
        saveQueueForResume()

        try {
            val mp = MediaPlayer().apply {
                setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
                setAudioAttributes(mediaAudioAttributes)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) addOnRoutingChangedListener(routingListener, mainHandler)
                setDataSource(file.absolutePath)
                setOnPreparedListener { player ->
                    if (player !== mediaPlayer) return@setOnPreparedListener
                    playerPrepared = true
                    currentDurationMs = player.duration.coerceAtLeast(0)
                    val savedPos = getSavedResumePosition(track, currentDurationMs)
                    if (savedPos > 0) {
                        player.seekTo(savedPos)
                        currentPositionMs = savedPos
                    } else {
                        currentPositionMs = 0
                    }

                    updateMediaSessionMetadata(track, currentDurationMs.toLong())
                    if (!playWhenPrepared) { publishPlaybackState(); return@setOnPreparedListener }
                    playWhenPrepared = false
                    if (!startWithAudioFocus(player)) return@setOnPreparedListener

                    if (playbackSpeed != 1.0f) {
                        applyPlaybackSpeedInternal()
                    }
                    if (audioPreset != "NORMAL") {
                        applyAudioPresetInternal()
                    }

                    updateMediaSessionMetadata(track, currentDurationMs.toLong())
                    updateMediaSessionPlaybackState()
                    startOrUpdateForegroundNotification(track)
                    emitStateToRN()
                }
                setOnCompletionListener { player ->
                    clearTrackResumePosition(track)

                    // "Bu Şarkı Bitince Kapat" uyku modu aktifse durdur
                    if (sleepStopAtEndOfTrack) {
                        sleepStopAtEndOfTrack = false
                        sleepTimerEndTimeMs = 0L
                        stopPlayerAndService()
                        return@setOnCompletionListener
                    }

                    // Tek Şarkı Tekrarı ("ONE") aktifse aynı şarkıyı baştan çal
                    if (repeatMode == "ONE") {
                        currentPositionMs = 0
                        player.seekTo(0)
                        startWithAudioFocus(player)
                        updateMediaSessionPlaybackState()
                        startOrUpdateForegroundNotification(track)
                        emitStateToRN()
                        return@setOnCompletionListener
                    }

                    if (playlist.size > 1) {
                        if (shuffleEnabled) {
                            skipToNext()
                        } else if (currentIndex + 1 < playlist.size || repeatMode == "ALL") {
                            skipToNext()
                        } else {
                            isPlayingState = false
                            abandonAudioFocus()
                            currentPositionMs = 0
                            player.seekTo(0)
                            updateMediaSessionPlaybackState()
                            startOrUpdateForegroundNotification(track)
                            emitStateToRN()
                        }
                    } else if (repeatMode == "ALL") {
                        currentPositionMs = 0
                        player.seekTo(0)
                        startWithAudioFocus(player)
                        updateMediaSessionPlaybackState()
                        startOrUpdateForegroundNotification(track)
                        emitStateToRN()
                    } else {
                        isPlayingState = false
                        abandonAudioFocus()
                        currentPositionMs = 0
                        player.seekTo(0)
                        updateMediaSessionPlaybackState()
                        startOrUpdateForegroundNotification(track)
                        emitStateToRN()
                    }
                }
                setOnErrorListener { _, what, extra ->
                    Log.e(TAG, "MediaPlayer hatası: what=$what extra=$extra")
                    isPlayingState = false
                    abandonAudioFocus()
                    emitStateToRN()
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
            startOrUpdateForegroundNotification(track)
        } catch (e: Exception) {
            Log.e(TAG, "Şarkı başlatılamadı", e)
            abandonAudioFocus()
            isPlayingState = false
            emitStateToRN()
        }
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer
        val track = playlist.getOrNull(currentIndex) ?: return
        if (mp == null) {
            playCurrentTrack()
            return
        }
        if (!playerPrepared) { playWhenPrepared = !playWhenPrepared; return }
        try {
            if (mp.isPlaying) {
                pausePlayback()
                return
            } else {
                if (!startWithAudioFocus(mp)) return
                if (playbackSpeed != 1.0f) {
                    applyPlaybackSpeedInternal()
                }
            }
            currentPositionMs = mp.currentPosition
            updateMediaSessionPlaybackState()
            startOrUpdateForegroundNotification(track)
            emitStateToRN()
        } catch (e: Exception) {
            Log.e(TAG, "togglePlayPause hatası", e)
        }
    }

    private fun skipToNext() {
        if (playlist.isEmpty()) return
        saveCurrentTrackResumePosition()
        currentIndex = if (shuffleEnabled && playlist.size > 1) {
            val candidates = playlist.indices.filter { it != currentIndex }
            candidates[Random.nextInt(candidates.size)]
        } else {
            (currentIndex + 1) % playlist.size
        }
        playCurrentTrack()
    }

    private fun skipToPrevious() {
        if (playlist.isEmpty()) return
        val mp = mediaPlayer
        if (mp != null && mp.currentPosition > 4000) {
            mp.seekTo(0)
            currentPositionMs = 0
            saveCurrentTrackResumePosition()
            updateMediaSessionPlaybackState()
            emitStateToRN()
            return
        }
        saveCurrentTrackResumePosition()
        currentIndex = if (shuffleEnabled && playlist.size > 1) {
            val candidates = playlist.indices.filter { it != currentIndex }
            candidates[Random.nextInt(candidates.size)]
        } else {
            if (currentIndex - 1 < 0) playlist.size - 1 else currentIndex - 1
        }
        playCurrentTrack()
    }

    private fun stopPlayerAndService() {
        saveCurrentTrackResumePosition()
        releaseMediaPlayer()
        isPlayingState = false
        currentPositionMs = 0
        currentDurationMs = 0
        currentIndex = -1
        emitStateToRN()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        stopSelf()
    }

    private fun releaseMediaPlayer() {
        playerPrepared = false
        playWhenPrepared = false
        isPlayingState = false
        abandonAudioFocus()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) mediaPlayer?.removeOnRoutingChangedListener(routingListener)
        releaseAudioEffects()
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {}
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
    }

    /**
     * Araç ekranı (ve kilit ekranı) düz kare kapağı gösterir; plak görünümü yalnızca telefon bildiriminde kalır.
     */
    private fun updateMediaSessionMetadata(track: PlaylistTrack, durationMs: Long) {
        val session = mediaSession ?: return
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, track.id)
            .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, track.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, track.uploader.ifEmpty { "Media Toolkit" })
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, track.uploader.ifEmpty { "Media Toolkit" })
            .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
            .putLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER, (currentIndex + 1).toLong())
            .putLong(MediaMetadata.METADATA_KEY_NUM_TRACKS, playlist.size.toLong())

        // Kapak yoksa plak değil, düz kare bir yer tutucu gösterilir.
        val artwork = currentCoverBitmap?.takeIf { !it.isRecycled } ?: defaultSquareArt()
        builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artwork)
        builder.putBitmap(MediaMetadata.METADATA_KEY_ART, artwork)
        builder.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, artwork)
        currentArtUri?.toString()?.let { uri ->
            builder.putString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, uri)
            builder.putString(MediaMetadata.METADATA_KEY_ART_URI, uri)
            builder.putString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI, uri)
        }
        session.setMetadata(builder.build())
    }

    private fun updateMediaSessionPlaybackState() {
        val session = mediaSession ?: return
        val stateInt = if (isPlayingState) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val speed = if (isPlayingState) playbackSpeed else 0.0f

        // Araç ekranındaki ek düğmeler: karışık çal ve tekrar (durumu simgeden okunur).
        val shuffleAction = PlaybackState.CustomAction.Builder(
            CUSTOM_SHUFFLE,
            if (shuffleEnabled) "Karışık çal: açık" else "Karışık çal: kapalı",
            drawableId(if (shuffleEnabled) themedIcon("mt_car_shuffle_on") else "mt_car_shuffle", android.R.drawable.ic_menu_rotate)
        ).build()
        val repeatAction = PlaybackState.CustomAction.Builder(
            CUSTOM_REPEAT,
            when (repeatMode) { "ALL" -> "Tekrar: tümü"; "ONE" -> "Tekrar: bu şarkı"; else -> "Tekrar: kapalı" },
            drawableId(when (repeatMode) { "ALL" -> themedIcon("mt_car_repeat_on"); "ONE" -> themedIcon("mt_car_repeat_one"); else -> "mt_car_repeat" },
                android.R.drawable.ic_menu_revert)
        ).build()
        val rewindAction = PlaybackState.CustomAction.Builder(
            CUSTOM_REWIND, "10 sn geri", drawableId("mt_car_replay10", android.R.drawable.ic_media_rew)
        ).build()
        val forwardAction = PlaybackState.CustomAction.Builder(
            CUSTOM_FORWARD, "10 sn ileri", drawableId("mt_car_forward10", android.R.drawable.ic_media_ff)
        ).build()
        val fxAction = PlaybackState.CustomAction.Builder(
            CUSTOM_FX,
            "Ses efekti: ${FX_LABELS[audioPreset] ?: "Normal"}",
            drawableId(if (audioPreset == "NORMAL") "mt_car_eq" else themedIcon("mt_car_eq_on"), android.R.drawable.ic_menu_manage)
        ).build()

        val state = PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_SEEK_TO or
                    PlaybackState.ACTION_STOP or
                    PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or
                    PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM or
                    PlaybackState.ACTION_PLAY_FROM_SEARCH
            )
            .setState(stateInt, currentPositionMs.toLong(), speed)
            .setActiveQueueItemId(if (currentIndex >= 0) currentIndex.toLong() else MediaSession.QueueItem.UNKNOWN_ID.toLong())
            // Araç ilk iki ek düğmeyi oynat düğmesinin yanında, kalanları "daha fazla" menüsünde gösterir.
            .addCustomAction(rewindAction)
            .addCustomAction(forwardAction)
            .addCustomAction(shuffleAction)
            .addCustomAction(repeatAction)
            .addCustomAction(fxAction)
            .build()
        session.setPlaybackState(state)
    }

    private fun createServiceActionIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, MusicPlayerService::class.java).apply {
            this.action = action
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getService(this, requestCode, intent, flags)
    }

    private fun buildNotification(track: PlaylistTrack): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = if (launchIntent != null) {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            PendingIntent.getActivity(this, 100, launchIntent, flags)
        } else null

        val prevPending = createServiceActionIntent(ACTION_PREV, 101)
        val playPausePending = createServiceActionIntent(ACTION_PLAY_PAUSE, 102)
        val nextPending = createServiceActionIntent(ACTION_NEXT, 103)
        val stopPending = createServiceActionIntent(ACTION_STOP, 104)

        val playPauseIcon = if (isPlayingState) {
            android.R.drawable.ic_media_pause
        } else {
            android.R.drawable.ic_media_play
        }
        val playPauseLabel = if (isPlayingState) "Duraklat" else "Oynat"

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val mediaStyle = Notification.MediaStyle()
            .setMediaSession(mediaSession?.sessionToken)
            .setShowActionsInCompactView(0, 1, 2)

        builder
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(track.title)
            .setContentText(track.uploader.ifEmpty { "Media Toolkit" })
            .setSubText("${currentIndex + 1} / ${playlist.size}")
            .setOngoing(isPlayingState)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setDeleteIntent(stopPending)
            .setStyle(mediaStyle)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_previous, "Önceki", prevPending).build())
            .addAction(Notification.Action.Builder(playPauseIcon, playPauseLabel, playPausePending).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_next, "Sonraki", nextPending).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Kapat", stopPending).build())

        val bmp = currentVinylBitmap
        if (bmp != null && !bmp.isRecycled) {
            builder.setLargeIcon(bmp)
        }

        if (contentPendingIntent != null) {
            builder.setContentIntent(contentPendingIntent)
        }

        return builder.build()
    }

    private fun startOrUpdateForegroundNotification(track: PlaylistTrack) {
        val notification = buildNotification(track)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Foreground bildirim hatası, NotificationManager ile güncelleniyor: ${e.message}")
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, notification)
        }
    }
}
