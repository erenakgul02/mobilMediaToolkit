package com.erenakgul02.mobilmediatoolkit.nativemodules

import android.Manifest
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.car.app.ScreenManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.car.app.AppManager
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.hardware.CarHardwareManager
import androidx.car.app.hardware.common.CarValue
import androidx.car.app.hardware.common.OnCarDataAvailableListener
import androidx.car.app.hardware.info.Speed
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.ItemList
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.validation.HostValidator
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Android Auto araç ekranında video: yalnızca araç park halindeyken görüntü gösterilir.
 * Araç hareket ederse görüntü kapanır, ses devam eder; araç durunca görüntü kendiliğinden geri gelir.
 */
class VideoCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
        }

    override fun onCreateSession(): Session = VideoCarSession()
}

class VideoCarSession : Session() {
    private var controller: CarVideoController? = null

    override fun onCarConfigurationChanged(newConfiguration: Configuration) {
        // Gece/gündüz geçişi: oynatıcı renklerini ve şablonları yenile.
        controller?.applyTheme()
        runCatching { carContext.getCarService(ScreenManager::class.java).top.invalidate() }
    }

    override fun onCreateScreen(intent: Intent): Screen {
        val controller = CarVideoController(carContext)
        this.controller = controller
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) = controller.release()
        })
        controller.start()
        return VideoLibraryScreen(carContext, controller)
    }
}

enum class CarMotion { PARKED, MOVING, UNKNOWN }

/** Uygulamadaki gece/gündüz temasıyla aynı renkler (src/theme.js). */
private data class CarPalette(
    val background: Int,
    val text: Int,
    val muted: Int,
    val accent: Int,
    val onAccent: Int,
    val scrim: Int,        // başlık ve ilerleme şeridinin arkasındaki geçiş
    val track: Int,        // ilerleme çubuğunun boş kısmı
) {
    companion object {
        val NIGHT = CarPalette(
            background = 0xFF080808.toInt(), text = 0xFFF5F5F5.toInt(), muted = 0xFFA6A6A6.toInt(),
            accent = 0xFFFF9B45.toInt(), onAccent = 0xFF16100B.toInt(),
            scrim = 0xCC000000.toInt(), track = 0x55FFFFFF,
        )
        val DAY = CarPalette(
            background = 0xFFFFFFFF.toInt(), text = 0xFF18221D.toInt(), muted = 0xFF66736B.toInt(),
            accent = 0xFF176B46.toInt(), onAccent = 0xFFFFFFFF.toInt(),
            scrim = 0xE6FFFFFF.toInt(), track = 0x33000000,
        )

        /** Araç farlar/saat ile gece-gündüz moduna geçer; ekran bunu izler. */
        fun of(context: CarContext): CarPalette = if (context.isDarkMode) NIGHT else DAY
    }
}

private object CarUi {

    fun icon(context: CarContext, name: String): CarIcon? {
        val id = context.resources.getIdentifier(name, "drawable", context.packageName)
        if (id == 0) return null
        return CarIcon.Builder(IconCompat.createWithResource(context, id)).build()
    }

    fun action(context: CarContext, iconName: String, title: String, onClick: () -> Unit): Action {
        val builder = Action.Builder().setOnClickListener { onClick() }
        val icon = icon(context, iconName)
        if (icon != null) builder.setIcon(icon) else builder.setTitle(title)
        return builder.build()
    }
}

class CarVideoController(private val carContext: CarContext) : SurfaceCallback {
    companion object {
        private const val TAG = "CarVideo"
        private const val MOVING_MPS = 13.89f      // ~4 km/sa üstü: hareket halinde
        private const val PARKED_MPS = 0.4f      // ~1.5 km/sa altı: duruyor
        private const val PARK_CONFIRM_MS = 3000L
        private const val GPS_STALE_MS = 5000L
        private const val CHROME_VISIBLE_MS = 4500L
        const val CAR_SPEED_PERMISSION = "com.google.android.gms.permission.CAR_SPEED"

        @Volatile
        private var active: CarVideoController? = null

        /** Telefonda müzik başlatılınca araçtaki video durur. */
        fun stopActive() {
            val controller = active ?: return
            controller.main.post { controller.stopPlayback() }
        }
    }

    val main = Handler(Looper.getMainLooper())
    private val listeners = linkedSetOf<() -> Unit>()

    // ---- Oynatma ----
    var items: List<CarMediaItem> = emptyList(); private set
    var index = -1; private set
    val current: CarMediaItem? get() = items.getOrNull(index)
    var isPlaying = false; private set
    private var player: MediaPlayer? = null
    private var prepared = false
    private var videoWidth = 0
    private var videoHeight = 0

    private val audioManager = carContext.getSystemService(AudioManager::class.java)
    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private var hasFocus = false
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(audioAttributes)
        .setOnAudioFocusChangeListener({ change ->
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> player?.setVolume(1f, 1f)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> player?.setVolume(0.3f, 0.3f)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause()
                AudioManager.AUDIOFOCUS_LOSS -> { pause(); abandonFocus() }
            }
        }, main).build()

    // ---- Park kilidi ----
    var motion = CarMotion.UNKNOWN; private set
    private var carSpeedMps: Float? = null
    private var gpsSpeedMps: Float? = null
    private var gpsAt = 0L
    private var belowSince = 0L
    private var speedRegistered = false
    private var gpsRegistered = false
    private var lastSourceRetry = 0L

    private val speedListener = OnCarDataAvailableListener<Speed> { speed ->
        val raw: CarValue<Float> = speed.rawSpeedMetersPerSecond
        val value = raw.value
        if (raw.status == CarValue.STATUS_SUCCESS && value != null) {
            main.post { carSpeedMps = abs(value); evaluateMotion() }
        }
    }

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (location.hasSpeed()) {
                gpsSpeedMps = location.speed
                gpsAt = SystemClock.elapsedRealtime()
                evaluateMotion()
            }
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Eski Android sürümleri için gerekli")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    // ---- Araç ekranına çizim ----
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var visibleArea: Rect? = null
    private var videoHolder: SurfaceHolder? = null
    private var chromeUntil = 0L
    private var views: CarVideoViews? = null

    private val ticker = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (now - lastSourceRetry > 5000L) { lastSourceRetry = now; startMotionSources() }
            evaluateMotion()
            renderProgress()
            main.postDelayed(this, 1000L)
        }
    }

    fun start() {
        active = this
        runCatching { carContext.getCarService(AppManager::class.java).setSurfaceCallback(this) }
            .onFailure { Log.w(TAG, "Araç ekranı yüzeyi alınamadı: ${it.message}") }
        startMotionSources()
        main.post(ticker)
    }

    fun release() {
        main.removeCallbacks(ticker)
        stopPlayback()
        releaseDisplay()
        if (speedRegistered) runCatching {
            carContext.getCarService(CarHardwareManager::class.java).carInfo.removeSpeedListener(speedListener)
        }
        if (gpsRegistered) runCatching { carContext.getSystemService(LocationManager::class.java).removeUpdates(gpsListener) }
        speedRegistered = false
        gpsRegistered = false
        listeners.clear()
        if (active === this) active = null
    }

    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }
    private fun notifyChanged() {
        renderState()
        listeners.toList().forEach { runCatching { it() } }
    }

    // ---------------- Oynatma ----------------

    fun play(list: List<CarMediaItem>, start: Int) {
        if (list.isEmpty()) return
        items = list
        index = start.coerceIn(0, list.size - 1)
        MusicPlayerService.pauseIfPlaying()
        VideoPlayerActivity.closeActive()
        prepareCurrent()
    }

    fun next() {
        if (index + 1 < items.size) { index++; prepareCurrent() }
    }

    private fun prepareCurrent() {
        releasePlayer()
        val item = current ?: return notifyChanged()
        videoWidth = 0
        videoHeight = 0
        try {
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(audioAttributes)
            mp.setDataSource(item.file.absolutePath)
            videoHolder?.takeIf { it.surface?.isValid == true }?.let { mp.setDisplay(it) }
            mp.setOnVideoSizeChangedListener { p, w, h ->
                if (p !== player) return@setOnVideoSizeChangedListener
                videoWidth = w
                videoHeight = h
                layoutVideo()
            }
            mp.setOnPreparedListener { p ->
                if (p !== player) return@setOnPreparedListener
                prepared = true
                resume()
            }
            mp.setOnCompletionListener { p ->
                if (p !== player) return@setOnCompletionListener
                if (index + 1 < items.size) { index++; prepareCurrent() }
                else { isPlaying = false; abandonFocus(); showChrome(); notifyChanged() }
            }
            mp.setOnErrorListener { p, what, extra ->
                Log.e(TAG, "Video oynatılamadı: what=$what extra=$extra")
                if (p === player) { isPlaying = false; abandonFocus(); notifyChanged() }
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            Log.e(TAG, "Video açılamadı", e)
            releasePlayer()
        }
        showChrome()
        notifyChanged()
    }

    fun togglePlayPause() = if (isPlaying) pause() else resume()

    fun resume() {
        val p = player
        if (p == null) { if (current != null) prepareCurrent(); return }
        if (!prepared) return
        if (!requestFocus()) return
        p.setVolume(1f, 1f)
        p.start()
        isPlaying = true
        showChrome()
        notifyChanged()
    }

    fun pause() {
        val p = player
        if (p != null && prepared && runCatching { p.isPlaying }.getOrDefault(false)) p.pause()
        isPlaying = false
        showChrome()
        notifyChanged()
    }

    fun seekBy(deltaMs: Int) {
        val p = player ?: return
        if (!prepared) return
        val duration = runCatching { p.duration }.getOrDefault(0).coerceAtLeast(0)
        val target = (runCatching { p.currentPosition }.getOrDefault(0) + deltaMs).coerceIn(0, duration)
        p.seekTo(target)
        showChrome()
        renderProgress()
    }

    fun stopPlayback() {
        releasePlayer()
        isPlaying = false
        abandonFocus()
        notifyChanged()
    }

    private fun releasePlayer() {
        val p = player ?: return
        player = null
        prepared = false
        runCatching { p.setDisplay(null) }
        runCatching { p.stop() }
        runCatching { p.release() }
    }

    private fun requestFocus(): Boolean {
        if (hasFocus) return true
        hasFocus = audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasFocus
    }

    private fun abandonFocus() {
        if (!hasFocus) return
        hasFocus = false
        runCatching { audioManager.abandonAudioFocusRequest(focusRequest) }
    }

    // ---------------- Park kilidi ----------------

    fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(carContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun requestMotionPermissions(onDone: () -> Unit) {
        val permissions = listOf(
            CAR_SPEED_PERMISSION,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        runCatching {
            carContext.requestPermissions(permissions) { _, _ ->
                main.post { startMotionSources(); evaluateMotion(); onDone() }
            }
        }.onFailure { Log.w(TAG, "İzin istenemedi: ${it.message}") }
    }

    private fun startMotionSources() {
        if (!speedRegistered) {
            try {
                carContext.getCarService(CarHardwareManager::class.java).carInfo
                    .addSpeedListener(ContextCompat.getMainExecutor(carContext), speedListener)
                speedRegistered = true
            } catch (e: Exception) {
                Log.i(TAG, "Araç hızı okunamıyor: ${e.message}")
            }
        }
        if (!gpsRegistered && hasLocationPermission()) {
            try {
                carContext.getSystemService(LocationManager::class.java)
                    .requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsListener, Looper.getMainLooper())
                gpsRegistered = true
            } catch (e: Exception) {
                Log.i(TAG, "GPS hızı okunamıyor: ${e.message}")
            }
        }
    }

    private fun currentSpeed(): Float? {
        carSpeedMps?.let { return it }
        val gps = gpsSpeedMps
        if (gps != null && SystemClock.elapsedRealtime() - gpsAt <= GPS_STALE_MS) return gps
        return null
    }

    private fun evaluateMotion() {
        val speed = currentSpeed()
        val now = SystemClock.elapsedRealtime()
        val next = when {
            speed == null -> CarMotion.UNKNOWN
            speed >= MOVING_MPS -> { belowSince = 0L; CarMotion.MOVING }
            speed <= PARKED_MPS -> when (motion) {
                CarMotion.PARKED, CarMotion.UNKNOWN -> CarMotion.PARKED
                CarMotion.MOVING -> {
                    if (belowSince == 0L) belowSince = now
                    if (now - belowSince >= PARK_CONFIRM_MS) CarMotion.PARKED else CarMotion.MOVING
                }
            }
            // Ara bölge (çok yavaş ilerleme): önceki durumu koru, beklemeyi sıfırla.
            else -> { belowSince = 0L; if (motion == CarMotion.UNKNOWN) CarMotion.MOVING else motion }
        }
        if (next != CarMotion.MOVING) belowSince = 0L
        if (next != motion) {
            motion = next
            if (next == CarMotion.PARKED) showChrome()
            notifyChanged()
        }
    }

    // ---------------- Araç ekranına çizim ----------------

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        val surface = surfaceContainer.surface ?: return
        releaseDisplay()
        surfaceWidth = surfaceContainer.width
        surfaceHeight = surfaceContainer.height
        try {
            val displayManager = carContext.getSystemService(DisplayManager::class.java)
            val display = displayManager.createVirtualDisplay(
                "MediaToolkitCarVideo", surfaceWidth, surfaceHeight, surfaceContainer.dpi, surface, 0
            )
            virtualDisplay = display
            val pres = Presentation(carContext, display.display)
            val built = CarVideoViews(pres.context, CarPalette.of(carContext))
            built.videoView.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    videoHolder = holder
                    player?.let { runCatching { it.setDisplay(holder) } }
                }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    if (videoHolder === holder) {
                        player?.let { runCatching { it.setDisplay(null) } }
                        videoHolder = null
                    }
                }
            })
            pres.setContentView(built.root)
            pres.show()
            presentation = pres
            views = built
            layoutVideo()
            applyInsets()
            renderState()
        } catch (e: Exception) {
            Log.e(TAG, "Araç ekranına çizim başlatılamadı", e)
            releaseDisplay()
        }
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        this.visibleArea = Rect(visibleArea)
        applyInsets()
    }

    override fun onStableAreaChanged(stableArea: Rect) {}

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) = releaseDisplay()

    private fun releaseDisplay() {
        player?.let { runCatching { it.setDisplay(null) } }
        videoHolder = null
        runCatching { presentation?.dismiss() }
        runCatching { virtualDisplay?.release() }
        presentation = null
        virtualDisplay = null
        views = null
    }

    /** Araç gece/gündüz moduna geçince oynatıcının renklerini günceller. */
    fun applyTheme() {
        main.post {
            views?.applyPalette(CarPalette.of(carContext))
            renderState()
        }
    }

    private fun showChrome() {
        chromeUntil = SystemClock.elapsedRealtime() + CHROME_VISIBLE_MS
    }

    /** Videoyu en-boy oranını bozmadan ekrana sığdırır. */
    private fun layoutVideo() {
        val v = views ?: return
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return
        val lp = v.videoView.layoutParams as FrameLayout.LayoutParams
        if (videoWidth > 0 && videoHeight > 0) {
            val scale = minOf(surfaceWidth.toFloat() / videoWidth, surfaceHeight.toFloat() / videoHeight)
            lp.width = (videoWidth * scale).toInt()
            lp.height = (videoHeight * scale).toInt()
        } else {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
        }
        lp.gravity = Gravity.CENTER
        v.videoView.layoutParams = lp
    }

    /** Başlık ve ilerleme çubuğu, Android Auto'nun düğmelerinin altında kalmasın. */
    private fun applyInsets() {
        val v = views ?: return
        val area = visibleArea ?: Rect(0, 0, surfaceWidth, surfaceHeight)
        val pad = v.dp(20f)
        (v.topBar.layoutParams as FrameLayout.LayoutParams).apply {
            leftMargin = area.left
            topMargin = area.top
            rightMargin = (surfaceWidth - area.right).coerceAtLeast(0)
            v.topBar.layoutParams = this
        }
        (v.bottomBar.layoutParams as FrameLayout.LayoutParams).apply {
            leftMargin = area.left
            rightMargin = (surfaceWidth - area.right).coerceAtLeast(0)
            bottomMargin = (surfaceHeight - area.bottom).coerceAtLeast(0)
            v.bottomBar.layoutParams = this
        }
        v.topBar.setPadding(pad, pad, pad, pad * 2)
        v.bottomBar.setPadding(pad, pad * 2, pad, pad)
    }

    private fun renderState() {
        val v = views ?: return
        val item = current
        v.idle.visibility = if (item == null) View.VISIBLE else View.GONE
        v.title.text = item?.title ?: ""
        v.subtitle.text = if (item == null) "" else buildString {
            append("Park halinde")
            if (items.size > 1) append("  ·  ${index + 1} / ${items.size}")
            if (!isPlaying) append("  ·  Duraklatıldı")
        }
        when (motion) {
            CarMotion.PARKED -> v.lock.visibility = View.GONE
            CarMotion.MOVING -> {
                v.lock.visibility = View.VISIBLE
                v.lockTitle.text = "Araç hareket halinde"
                v.lockBody.text = if (isPlaying) "Görüntü, araç durunca kendiliğinden geri gelecek.\nSes çalmaya devam ediyor."
                    else "Görüntü, araç durunca kendiliğinden geri gelecek."
            }
            CarMotion.UNKNOWN -> {
                v.lock.visibility = View.VISIBLE
                v.lockTitle.text = "Araç hızı okunamıyor"
                v.lockBody.text = "Video yalnızca park halindeyken gösterilir.\nSağ alttaki izin düğmesine dokunun ya da telefonda konum iznini verin."
            }
        }
        renderProgress()
    }

    private fun renderProgress() {
        val v = views ?: return
        val p = player
        val duration = if (p != null && prepared) runCatching { p.duration }.getOrDefault(0) else 0
        val position = if (p != null && prepared) runCatching { p.currentPosition }.getOrDefault(0) else 0
        v.progress.max = duration.coerceAtLeast(1)
        v.progress.progress = position.coerceAtLeast(0)
        v.time.text = if (duration > 0) "${CarMediaLibrary.formatDuration(position.toLong()).ifEmpty { "0:00" }} / ${CarMediaLibrary.formatDuration(duration.toLong())}" else ""
        val showChromeNow = current != null && (!isPlaying || SystemClock.elapsedRealtime() < chromeUntil)
        val target = if (showChromeNow) View.VISIBLE else View.INVISIBLE
        if (v.topBar.visibility != target) { v.topBar.visibility = target; v.bottomBar.visibility = target }
    }
}

/** Araç ekranındaki oynatıcı görünümü: tam ekran video, üstte başlık, altta ilerleme, kilit katmanı. */
private class CarVideoViews(context: Context, palette: CarPalette) {
    private val metrics = context.resources.displayMetrics
    fun dp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, metrics).toInt()
    private fun sp(view: TextView, value: Float) = view.setTextSize(TypedValue.COMPLEX_UNIT_SP, value)

    val root = FrameLayout(context)
    val videoView = SurfaceView(context)
    val topBar = LinearLayout(context)
    val title = TextView(context)
    val subtitle = TextView(context)
    val bottomBar = LinearLayout(context)
    val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
    val time = TextView(context)
    val lock = LinearLayout(context)
    val lockTitle = TextView(context)
    val lockBody = TextView(context)
    val idle = LinearLayout(context)
    private val idleBrand = TextView(context)
    private val idleTitle = TextView(context)
    private val idleHint = TextView(context)
    private val badge = TextView(context)

    init {
        root.addView(videoView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))

        // Üst bilgi şeridi
        topBar.orientation = LinearLayout.VERTICAL
        sp(title, 22f); title.typeface = Typeface.DEFAULT_BOLD
        title.maxLines = 1; title.ellipsize = android.text.TextUtils.TruncateAt.END
        sp(subtitle, 14f)
        topBar.addView(title)
        topBar.addView(subtitle)
        root.addView(topBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Alt ilerleme şeridi
        bottomBar.orientation = LinearLayout.VERTICAL
        bottomBar.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6f)))
        sp(time, 14f)
        bottomBar.addView(time, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) })
        root.addView(bottomBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        // Seçim yapılmadığında
        idle.orientation = LinearLayout.VERTICAL
        idle.gravity = Gravity.CENTER
        idleBrand.text = "Media Toolkit"; sp(idleBrand, 14f); idleBrand.gravity = Gravity.CENTER
        idleTitle.text = "Park halinde video"; sp(idleTitle, 28f); idleTitle.typeface = Typeface.DEFAULT_BOLD; idleTitle.gravity = Gravity.CENTER
        idleHint.text = "Listeden bir video seçin."; sp(idleHint, 16f); idleHint.gravity = Gravity.CENTER
        idle.addView(idleBrand); idle.addView(idleTitle); idle.addView(idleHint)
        root.addView(idle, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Park kilidi katmanı (görüntüyü tamamen örter)
        lock.orientation = LinearLayout.VERTICAL
        lock.gravity = Gravity.CENTER
        lock.isClickable = true
        badge.text = "PARK KİLİDİ"
        sp(badge, 12f); badge.typeface = Typeface.DEFAULT_BOLD
        badge.setPadding(dp(12f), dp(4f), dp(12f), dp(4f))
        lock.addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(16f) })
        sp(lockTitle, 26f); lockTitle.typeface = Typeface.DEFAULT_BOLD; lockTitle.gravity = Gravity.CENTER
        sp(lockBody, 16f); lockBody.gravity = Gravity.CENTER
        lock.addView(lockTitle)
        lock.addView(lockBody, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })
        lock.visibility = View.VISIBLE
        root.addView(lock, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        applyPalette(palette)
    }

    /** Gece (siyah/turuncu) ya da gündüz (beyaz/yeşil) renklerini uygular. */
    fun applyPalette(p: CarPalette) {
        val clear = p.scrim and 0x00FFFFFF
        root.setBackgroundColor(p.background)
        lock.setBackgroundColor(p.background)
        topBar.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(p.scrim, clear))
        bottomBar.background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(p.scrim, clear))
        title.setTextColor(p.text)
        subtitle.setTextColor(p.accent)
        time.setTextColor(p.muted)
        progress.progressTintList = android.content.res.ColorStateList.valueOf(p.accent)
        progress.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(p.track)
        idleBrand.setTextColor(p.accent)
        idleTitle.setTextColor(p.text)
        idleHint.setTextColor(p.muted)
        badge.setTextColor(p.onAccent)
        badge.background = GradientDrawable().apply { setColor(p.accent); cornerRadius = dp(12f).toFloat() }
        lockTitle.setTextColor(p.text)
        lockBody.setTextColor(p.muted)
    }
}

/** Araç ekranındaki video listesi: kapaklı ızgara. */
class VideoLibraryScreen(carContext: CarContext, private val controller: CarVideoController) : Screen(carContext) {
    private var videos: List<CarMediaItem>? = null
    private val thumbs = mutableMapOf<String, Bitmap>()
    private val loader = Executors.newSingleThreadExecutor()
    private val onControllerChange: () -> Unit = { invalidate() }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                controller.addListener(onControllerChange)
                load()
            }
            override fun onStop(owner: LifecycleOwner) = controller.removeListener(onControllerChange)
            override fun onDestroy(owner: LifecycleOwner) { loader.shutdownNow() }
        })
    }

    private fun gridLimit(): Int = runCatching {
        carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_GRID)
    }.getOrDefault(6).coerceAtLeast(1)

    private fun load() {
        val limit = gridLimit()
        runCatching {
            loader.execute {
                val list = runCatching { CarMediaLibrary.videos() }.getOrDefault(emptyList())
                val loaded = mutableMapOf<String, Bitmap>()
                for (item in list.take(limit)) {
                    val file = CarArtwork.existing(carContext, item.artKey)
                        ?: CarArtwork.extractFromMedia(carContext, item.file, item.artKey)
                    file?.let { CarArtwork.decode(it, 256) }?.let { loaded[item.artKey] = it }
                }
                controller.main.post {
                    videos = list
                    thumbs.putAll(loaded)
                    invalidate()
                }
            }
        }
    }

    override fun onGetTemplate(): Template {
        @Suppress("DEPRECATION")
        val builder = GridTemplate.Builder().setTitle("Park halinde video").setHeaderAction(Action.APP_ICON)
        val list = videos ?: return builder.setLoading(true).build()

        val itemList = ItemList.Builder()
        if (list.isEmpty()) itemList.setNoItemsMessage("Henüz indirilmiş video yok. Telefondan MP4 indirin.")
        list.take(gridLimit()).forEachIndexed { position, item ->
            val image = thumbs[item.artKey]?.let { CarIcon.Builder(IconCompat.createWithBitmap(it)).build() } ?: CarIcon.APP_ICON
            val text = listOf(CarMediaLibrary.formatDuration(item.durationMs), item.artist.takeIf { it != "Media Toolkit" })
                .filterNotNull().filter { it.isNotBlank() }.joinToString(" · ")
            val grid = GridItem.Builder()
                .setTitle(item.title)
                .setImage(image, GridItem.IMAGE_TYPE_LARGE)
                .setOnClickListener {
                    controller.play(list, position)
                    screenManager.push(VideoPlayerScreen(carContext, controller))
                }
            if (text.isNotBlank()) grid.setText(text)
            itemList.addItem(grid.build())
        }
        builder.setSingleList(itemList.build())

        if (controller.current != null) {
            builder.setActionStrip(ActionStrip.Builder().addAction(
                Action.Builder().setTitle("Oynatıcı").setOnClickListener {
                    screenManager.push(VideoPlayerScreen(carContext, controller))
                }.build()
            ).build())
        }
        return builder.build()
    }
}

/** Tam ekran oynatıcı: video araç ekranının harita yüzeyine çizilir, düğmeler Android Auto'nundur. */
class VideoPlayerScreen(carContext: CarContext, private val controller: CarVideoController) : Screen(carContext) {
    private val onControllerChange: () -> Unit = { invalidate() }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = controller.addListener(onControllerChange)
            override fun onStop(owner: LifecycleOwner) = controller.removeListener(onControllerChange)
        })
    }

    override fun onGetTemplate(): Template {
        val ctx = carContext
        val actions = ActionStrip.Builder()
            .addAction(CarUi.action(ctx, "mt_car_list", "Liste") { screenManager.pop() })
            .addAction(CarUi.action(ctx, "mt_car_rewind", "-10 sn") { controller.seekBy(-10_000) })
            .addAction(
                if (controller.isPlaying) CarUi.action(ctx, "mt_car_pause", "Duraklat") { controller.togglePlayPause() }
                else CarUi.action(ctx, "mt_car_play", "Oynat") { controller.togglePlayPause() }
            )
            .addAction(CarUi.action(ctx, "mt_car_forward", "+10 sn") { controller.seekBy(10_000) })
            .build()

        val mapActions = ActionStrip.Builder()
            .addAction(CarUi.action(ctx, "mt_car_next", "Sonraki") { controller.next() })
        if (controller.motion == CarMotion.UNKNOWN) {
            mapActions.addAction(CarUi.action(ctx, "mt_car_permission", "İzin ver") {
                controller.requestMotionPermissions { invalidate() }
            })
        }

        return NavigationTemplate.Builder()
            .setActionStrip(actions)
            .setMapActionStrip(mapActions.build())
            .setBackgroundColor(CarColor.createCustom(Color.WHITE, Color.BLACK)) // gündüz beyaz, gece siyah
            .build()
    }
}
