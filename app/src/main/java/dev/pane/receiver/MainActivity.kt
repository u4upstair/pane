package dev.pane.receiver

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

/**
 * One screen, four layers:
 *  1. a SurfaceView that always exists, so the video decoder can start the instant frames arrive,
 *  2. a freeze-frame of the last picture, shown briefly when you come back to the app,
 *  3. the home screen (inflated from layout/ or layout-land/, rebuilt when the window changes size),
 *  4. a small overlay with controls that appears when you tap the picture.
 *
 * While streaming, [ZoomController] handles pinch, pan, double-tap and the single tap that shows
 * or hides the overlay.
 */
class MainActivity : Activity() {

    private val core: ReceiverCore get() = (application as PaneApp).core
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var root: FrameLayout
    private lateinit var video: SurfaceView
    private lateinit var freeze: ImageView
    private lateinit var homeHost: FrameLayout
    private lateinit var overlay: View
    private lateinit var overlayInfo: TextView
    private lateinit var overlayPicture: SegmentedControl
    private lateinit var overlayPictureHint: TextView
    private lateinit var overlaySound: SegmentedControl
    private lateinit var overlayReconnect: Button
    private lateinit var zoomPill: TextView
    private lateinit var zoom: ZoomController

    // Views of the home screen (re-bound every time it is inflated)
    private lateinit var heroCard: View
    private lateinit var headlineChip: TextView
    private lateinit var statusLead: TextView
    private lateinit var statusSub: TextView
    private lateinit var waveView: WaveView
    private lateinit var paneGlyph: PaneGlyph
    private lateinit var toggleButton: Button
    private lateinit var pictureTiles: TileSelector
    private lateinit var pictureSummary: TextView
    private lateinit var pictureNote: TextView
    private lateinit var soundTiles: TileSelector
    private lateinit var soundHint: TextView

    private var heroColor = 0
    private var heroColorAnimator: ValueAnimator? = null
    private var entrancePending = true

    private val qualities = listOf(
        DisplayProfile.Quality.AUTO,
        DisplayProfile.Quality.HD,
        DisplayProfile.Quality.QHD,
        DisplayProfile.Quality.UHD,
    )
    private val soundTargets = listOf(AudioOutput.Target.PHONE, AudioOutput.Target.MAC)

    private var streamMode = false

    /** Quality picked in the overlay but not applied yet (applied by "Reconnect"). */
    private var pendingQuality: DisplayProfile.Quality? = null

    // Freeze-frame
    private var snapshot: Bitmap? = null
    private var frozenBitmap: Bitmap? = null
    private var lastVideoW = 0
    private var lastVideoH = 0

    private val stateListener: () -> Unit = { ui.post { render() } }

    private val hideOverlay = Runnable { overlay.visibility = View.GONE }
    private val tickOverlay = object : Runnable {
        override fun run() {
            if (overlay.visibility == View.VISIBLE) {
                updateOverlayInfo()
                ui.postDelayed(this, 1000)
            }
        }
    }
    private val hideFreeze = Runnable { hideFreezeFrame() }
    private val hidePill = Runnable {
        zoomPill.animate().alpha(0f).setDuration(150).withEndAction { zoomPill.visibility = View.GONE }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }

        setContentView(R.layout.activity_main)
        root = findViewById(R.id.root)
        video = findViewById(R.id.video)
        freeze = findViewById(R.id.freeze)
        homeHost = findViewById(R.id.homeHost)
        overlay = findViewById(R.id.overlay)
        overlayInfo = findViewById(R.id.overlayInfo)
        overlayPicture = findViewById(R.id.overlayPicture)
        overlayPictureHint = findViewById(R.id.overlayPictureHint)
        overlaySound = findViewById(R.id.overlaySound)
        overlayReconnect = findViewById(R.id.overlayReconnect)
        zoomPill = findViewById(R.id.zoomPill)

        // Keep the overlay controls out of the camera cut-out / notch.
        overlay.setOnApplyWindowInsetsListener { v, insets ->
            var l = 0
            var t = 0
            var r = 0
            var b = 0
            if (Build.VERSION.SDK_INT >= 28) {
                insets.displayCutout?.let {
                    l = it.safeInsetLeft
                    t = it.safeInsetTop
                    r = it.safeInsetRight
                    b = it.safeInsetBottom
                }
            }
            v.setPadding(l, t, r, b)
            insets
        }

        video.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                VideoOutput.onSurfaceReady(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                VideoOutput.onSurfaceLost()
            }
        })

        // Pinch / pan / double-tap on the whole window; a single tap still shows or hides the overlay.
        zoom = ZoomController(
            context = this,
            container = root,
            views = listOf(video, freeze),
            onTap = { toggleOverlay() },
            onZoomChanged = { showZoomPill(it) },
        )
        root.setOnTouchListener(zoom)

        // The window can change size without a configuration change we see first (split-screen drag).
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) fitSurface()
        }

        setUpOverlayControls()
        inflateHome()
    }

    override fun onStart() {
        super.onStart()
        ReceiverState.addListener(stateListener)
        showFreezeFrameIfAny()
        render()
    }

    override fun onPause() {
        super.onPause()
        captureSnapshot()
    }

    override fun onStop() {
        ReceiverState.removeListener(stateListener)
        ui.removeCallbacks(hideOverlay)
        super.onStop()
    }

    /** Rotation, split-screen, fold/unfold, font size: rebuild the layout, keep the decoder. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        inflateHome()
        render()
        zoom.reset()
        fitSurface()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (streamMode && overlay.visibility != View.VISIBLE) {
            showOverlay()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    // ---------------------------------------------------------------- home screen

    private val pressFeedback = View.OnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN ->
                v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                v.animate().scaleX(1f).scaleY(1f).setDuration(200).setInterpolator(OvershootInterpolator(2.5f)).start()
        }
        false
    }

    private fun inflateHome() {
        heroColorAnimator?.cancel()
        heroColor = 0 // the new hero card gets its colour straight away, not animated
        homeHost.removeAllViews()
        LayoutInflater.from(this).inflate(R.layout.home, homeHost, true)

        heroCard = homeHost.findViewById(R.id.heroCard)
        heroCard.background = heroCard.background.mutate()
        headlineChip = homeHost.findViewById(R.id.headlineChip)
        statusLead = homeHost.findViewById(R.id.statusLead)
        statusSub = homeHost.findViewById(R.id.statusSub)
        waveView = homeHost.findViewById(R.id.waveView)
        paneGlyph = homeHost.findViewById(R.id.paneGlyph)
        toggleButton = homeHost.findViewById(R.id.toggleButton)
        pictureTiles = homeHost.findViewById(R.id.pictureTiles)
        pictureSummary = homeHost.findViewById(R.id.pictureSummary)
        pictureNote = homeHost.findViewById(R.id.pictureNote)
        soundTiles = homeHost.findViewById(R.id.soundTiles)
        soundHint = homeHost.findViewById(R.id.soundHint)

        toggleButton.setOnClickListener {
            if (core.running) core.stop() else core.start()
        }
        toggleButton.setOnTouchListener(pressFeedback)
        homeHost.findViewById<View>(R.id.diagnosticsLink).apply {
            setOnClickListener { startActivity(Intent(this@MainActivity, DiagnosticsActivity::class.java)) }
            setOnTouchListener(pressFeedback)
        }
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        homeHost.findViewById<TextView>(R.id.versionText).text = getString(R.string.footer_version, version)

        pictureTiles.setOptions(qualities.map { qualityLabel(it) to qualityCaption(it) })
        pictureTiles.onSelectionChanged = { i ->
            DisplayProfile.setQuality(this, qualities[i])
            renderPicture()
        }
        soundTiles.setOptions(soundTargets.map { soundLabel(it) to soundCaption(it) })
        soundTiles.onSelectionChanged = { i ->
            core.setAudioOutput(soundTargets[i])
            renderSound()
        }
    }

    private fun render() {
        val phase = ReceiverState.phase
        val streaming = phase == ReceiverState.Phase.STREAMING
        homeHost.visibility = if (streaming) View.GONE else View.VISIBLE
        if (streaming) {
            enterStreamMode()
        } else {
            leaveStreamMode()
            applyBars(light = true)
            renderStatus(phase)
            renderPicture()
            renderSound()
            if (entrancePending) {
                entrancePending = false
                playEntrance()
            }
        }
    }

    private fun renderStatus(phase: ReceiverState.Phase) {
        val name = core.identity.name
        val chip: String
        val lead: String
        val sub: String
        val hero: Int
        when (phase) {
            ReceiverState.Phase.OFF -> {
                chip = getString(R.string.chip_off)
                lead = getString(R.string.lead_off)
                sub = getString(R.string.sub_off)
                hero = getColor(R.color.hero_off)
            }
            ReceiverState.Phase.READY -> {
                chip = getString(R.string.chip_ready)
                lead = getString(R.string.lead_ready, name)
                sub = getString(R.string.sub_ready)
                hero = getColor(R.color.hero_ready)
            }
            else -> {
                chip = getString(R.string.chip_connecting)
                lead = getString(R.string.lead_connecting)
                sub = getString(R.string.sub_connecting)
                hero = getColor(R.color.hero_connecting)
            }
        }
        setHeroColor(hero)
        waveView.setPhase(phase)
        paneGlyph.setPhase(phase)
        swapText(headlineChip, chip)
        swapText(statusLead, lead)

        // A problem or a one-off notice takes the place of the normal sentence so it is impossible to miss.
        val err = ReceiverState.error
        val notice = ReceiverState.notice
        swapText(statusSub, err ?: notice ?: sub)
        statusSub.setTextColor(getColor(if (err != null || notice != null) R.color.ink else R.color.ink_soft))

        if (phase == ReceiverState.Phase.OFF) {
            toggleButton.setText(R.string.action_start)
            toggleButton.setBackgroundResource(R.drawable.bg_button_ink)
            toggleButton.setTextColor(getColor(R.color.on_brand))
        } else {
            toggleButton.setText(R.string.action_stop)
            toggleButton.setBackgroundResource(R.drawable.bg_button_ink_outline)
            toggleButton.setTextColor(getColor(R.color.ink))
        }
    }

    private fun renderPicture() {
        val selected = DisplayProfile.quality(this)
        pictureTiles.select(qualities.indexOf(selected))
        val mode = DisplayProfile.resolve(this, selected)
        pictureSummary.text = getString(R.string.quality_summary, mode.width, mode.height, mode.fps)
        val note = when {
            mode.limited -> getString(R.string.quality_limited)
            ReceiverState.phase == ReceiverState.Phase.CONNECTING -> getString(R.string.quality_applies_later)
            else -> null
        }
        pictureNote.visibility = if (note == null) View.GONE else View.VISIBLE
        pictureNote.text = note ?: ""
        pictureNote.setTextColor(getColor(if (mode.limited) R.color.warn_ink else R.color.ink_muted))
    }

    private fun renderSound() {
        val target = AudioOutput.get(this)
        soundTiles.select(soundTargets.indexOf(target))
        soundHint.setText(if (target == AudioOutput.Target.PHONE) R.string.sound_hint_pane else R.string.sound_hint_mac)
    }

    private fun qualityLabel(q: DisplayProfile.Quality): String = getString(
        when (q) {
            DisplayProfile.Quality.AUTO -> R.string.quality_auto
            DisplayProfile.Quality.HD -> R.string.quality_hd
            DisplayProfile.Quality.QHD -> R.string.quality_qhd
            DisplayProfile.Quality.UHD -> R.string.quality_uhd
        }
    )

    private fun qualityCaption(q: DisplayProfile.Quality): String = getString(
        when (q) {
            DisplayProfile.Quality.AUTO -> R.string.quality_auto_cap
            DisplayProfile.Quality.HD -> R.string.quality_hd_cap
            DisplayProfile.Quality.QHD -> R.string.quality_qhd_cap
            DisplayProfile.Quality.UHD -> R.string.quality_uhd_cap
        }
    )

    private fun soundLabel(t: AudioOutput.Target): String = getString(
        if (t == AudioOutput.Target.PHONE) R.string.sound_pane else R.string.sound_mac
    )

    private fun soundCaption(t: AudioOutput.Target): String = getString(
        if (t == AudioOutput.Target.PHONE) R.string.sound_pane_cap else R.string.sound_mac_cap
    )

    // ---- home animations

    /** The hero card eases from one state colour to the next. */
    private fun setHeroColor(target: Int) {
        if (heroColor == target) return
        val bg = heroCard.background as? GradientDrawable
        heroColorAnimator?.cancel()
        val from = heroColor
        heroColor = target
        if (from == 0 || !ValueAnimator.areAnimatorsEnabled() || !heroCard.isShown) {
            bg?.setColor(target)
            return
        }
        heroColorAnimator = ValueAnimator.ofObject(ArgbEvaluator(), from, target).apply {
            duration = 450
            addUpdateListener { bg?.setColor(it.animatedValue as Int) }
            start()
        }
    }

    /** Changes a text with a short slide-and-fade instead of a hard swap. */
    private fun swapText(tv: TextView, text: String) {
        tv.setTag(R.id.swap_target, text)
        if (tv.text.toString() == text) return
        if (!ValueAnimator.areAnimatorsEnabled() || tv.text.isNullOrEmpty() || !tv.isShown) {
            tv.animate().cancel()
            tv.alpha = 1f
            tv.translationY = 0f
            tv.text = text
            return
        }
        val dy = 8 * resources.displayMetrics.density
        tv.animate().cancel()
        tv.animate().alpha(0f).translationY(-dy).setDuration(120).withEndAction {
            tv.text = tv.getTag(R.id.swap_target) as? String ?: text
            tv.translationY = dy
            tv.animate().alpha(1f).translationY(0f).setDuration(220)
                .setInterpolator(DecelerateInterpolator()).start()
        }.start()
    }

    /** Hero, button, Picture, Sound and the version line rise into place one after the other. */
    private fun playEntrance() {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        val dy = 28 * resources.displayMetrics.density
        val ids = intArrayOf(R.id.heroCard, R.id.toggleButton, R.id.sectionPicture, R.id.sectionSound, R.id.versionText)
        ids.forEachIndexed { i, id ->
            val v = homeHost.findViewById<View>(id) ?: return@forEachIndexed
            v.alpha = 0f
            v.translationY = dy
            v.animate().alpha(1f).translationY(0f)
                .setStartDelay(70L * i).setDuration(450)
                .setInterpolator(DecelerateInterpolator(2f)).start()
        }
        paneGlyph.pop()
    }

    /** Light status and navigation bars for the home screen, dark ones for the picture. */
    private fun applyBars(light: Boolean) {
        val color = getColor(if (light) R.color.home_bg else R.color.bg)
        window.statusBarColor = color
        window.navigationBarColor = color
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (light) mask else 0, mask)
        } else {
            @Suppress("DEPRECATION")
            val d = window.decorView
            val mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            @Suppress("DEPRECATION")
            d.systemUiVisibility = if (light) d.systemUiVisibility or mask else d.systemUiVisibility and mask.inv()
        }
    }

    // ---------------------------------------------------------------- streaming

    private fun enterStreamMode() {
        if (!streamMode) {
            streamMode = true
            zoom.enabled = true
            zoom.reset()
            pendingQuality = null
            // The Mac sends a landscape picture, so use the long side of the phone.
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            applyImmersive(true)
            applyBars(light = false)
            showOverlay()
        }
        fitSurface()
    }

    private fun leaveStreamMode() {
        if (streamMode) {
            streamMode = false
            zoom.enabled = false
            zoom.reset()
            hideZoomPill()
            hideFreezeFrame()
            snapshot = null
            pendingQuality = null
            lastVideoW = 0
            lastVideoH = 0
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            applyImmersive(false)
            entrancePending = true
            ui.removeCallbacks(hideOverlay)
            overlay.visibility = View.GONE
            val full = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
            video.layoutParams = full
            freeze.layoutParams = FrameLayout.LayoutParams(full)
        }
    }

    private fun toggleOverlay() {
        if (overlay.visibility == View.VISIBLE) {
            ui.removeCallbacks(hideOverlay)
            overlay.visibility = View.GONE
        } else {
            showOverlay()
        }
    }

    private fun showOverlay() {
        overlay.visibility = View.VISIBLE
        overlay.requestApplyInsets()
        renderOverlayControls()
        updateOverlayInfo()
        ui.removeCallbacks(tickOverlay)
        ui.postDelayed(tickOverlay, 1000)
        keepOverlayAlive()
    }

    private fun keepOverlayAlive() {
        ui.removeCallbacks(hideOverlay)
        ui.postDelayed(hideOverlay, 6000)
    }

    private fun updateOverlayInfo() {
        overlayInfo.text = getString(
            R.string.overlay_info, ReceiverState.videoWidth, ReceiverState.videoHeight, ReceiverState.fps
        )
    }

    // ---- overlay controls

    private fun setUpOverlayControls() {
        overlayPicture.setOptions(qualities.map { qualityLabel(it) })
        overlayPicture.onSelectionChanged = { i ->
            pendingQuality = qualities[i]
            renderOverlayControls()
            keepOverlayAlive()
        }
        overlaySound.setOptions(soundTargets.map { soundLabel(it) })
        overlaySound.onSelectionChanged = { i ->
            core.setAudioOutput(soundTargets[i])
            renderOverlayControls()
            keepOverlayAlive()
        }
        overlayReconnect.setOnClickListener { applyPendingQuality() }
        findViewById<Button>(R.id.overlayDisconnect).setOnClickListener { core.disconnect() }
    }

    /** What the running stream was set up with: the Mac only reads the quality when it connects. */
    private fun activeQuality(): DisplayProfile.Quality = DisplayProfile.advertised ?: DisplayProfile.quality(this)

    private fun renderOverlayControls() {
        val active = activeQuality()
        val pending = pendingQuality ?: active
        overlayPicture.select(qualities.indexOf(pending))
        val differs = pending != active
        overlayReconnect.visibility = if (differs) View.VISIBLE else View.GONE
        overlayPictureHint.visibility = if (differs) View.VISIBLE else View.GONE
        if (differs) {
            overlayReconnect.text = getString(R.string.overlay_reconnect, qualityLabel(pending))
            overlayPictureHint.text = getString(R.string.overlay_reconnect_hint, core.identity.name)
        }
        overlaySound.select(soundTargets.indexOf(AudioOutput.get(this)))
    }

    /**
     * AirPlay lets the Mac decide the stream size and it reads our wishes only when it connects, so a
     * new quality means: remember it, drop the connection (server and mDNS stay up) and ask the person
     * to pick the receiver again on the Mac.
     */
    private fun applyPendingQuality() {
        val q = pendingQuality ?: return
        if (q == activeQuality()) return
        DisplayProfile.setQuality(this, q)
        val mode = DisplayProfile.resolve(this, q)
        LogBus.log("Picture quality ${q.key} chosen in the overlay, ${mode.width}x${mode.height} applies on the next connect")
        ReceiverState.setNotice(getString(R.string.notice_picture_set, mode.width, mode.height, core.identity.name))
        pendingQuality = null
        core.disconnect()
    }

    // ---- fitting and zoom

    /** Keep the picture's aspect ratio, centred, whatever the window size is (rotation, split-screen...). */
    private fun fitSurface() {
        val vw = ReceiverState.videoWidth
        val vh = ReceiverState.videoHeight
        if (!streamMode || vw <= 0 || vh <= 0) return
        val cw = root.width
        val ch = root.height
        if (cw <= 0 || ch <= 0) {
            root.post { fitSurface() }
            return
        }
        if (vw != lastVideoW || vh != lastVideoH) {
            lastVideoW = vw
            lastVideoH = vh
            zoom.reset() // a new stream or size starts at 1x
        }
        val scale = minOf(cw.toFloat() / vw, ch.toFloat() / vh)
        val w = (vw * scale).toInt()
        val h = (vh * scale).toInt()
        val lp = video.layoutParams as? FrameLayout.LayoutParams
        if (lp == null || lp.width != w || lp.height != h || lp.gravity != Gravity.CENTER) {
            video.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
            freeze.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        }
        zoom.setContentSize(w, h)
    }

    private fun showZoomPill(scale: Float) {
        zoomPill.animate().cancel()
        zoomPill.text = getString(R.string.zoom_pill, scale)
        zoomPill.alpha = 1f
        zoomPill.visibility = View.VISIBLE
        ui.removeCallbacks(hidePill)
        ui.postDelayed(hidePill, 700)
    }

    private fun hideZoomPill() {
        ui.removeCallbacks(hidePill)
        zoomPill.animate().cancel()
        zoomPill.visibility = View.GONE
    }

    // ---- freeze-frame (safety net for the black screen after returning to the app)

    /** Grab what is on screen while the surface still exists. It is shown again in onStart. */
    private fun captureSnapshot() {
        snapshot = null
        if (!streamMode || !ReceiverState.streaming || Build.VERSION.SDK_INT < 24) return
        if (!video.holder.surface.isValid || video.width <= 0 || video.height <= 0) return
        val k = min(1f, 1920f / max(video.width, video.height))
        val bw = max(2, (video.width * k).toInt())
        val bh = max(2, (video.height * k).toInt())
        val bmp = try {
            Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        } catch (e: Exception) {
            LogBus.log("Freeze-frame: bitmap allocation failed (${e.javaClass.simpleName})")
            return
        }
        try {
            PixelCopy.request(video, bmp, { result ->
                if (result == PixelCopy.SUCCESS) {
                    snapshot = bmp
                } else {
                    bmp.recycle()
                }
            }, ui)
        } catch (e: Exception) {
            LogBus.log("Freeze-frame: PixelCopy failed (${e.javaClass.simpleName}: ${e.message})")
            bmp.recycle()
        }
    }

    private fun showFreezeFrameIfAny() {
        val bmp = snapshot ?: return
        snapshot = null
        if (!ReceiverState.streaming) {
            bmp.recycle()
            return
        }
        frozenBitmap?.let { if (it !== bmp) it.recycle() }
        frozenBitmap = bmp
        (video.layoutParams as? FrameLayout.LayoutParams)?.let { freeze.layoutParams = FrameLayout.LayoutParams(it) }
        freeze.setImageBitmap(bmp)
        freeze.visibility = View.VISIBLE
        zoom.refresh() // same transform as the video
        ui.removeCallbacks(hideFreeze)
        // Removed shortly after the first fresh frame is on the real surface.
        VideoOutput.onFirstFrame = { ui.postDelayed(hideFreeze, 90) }
        LogBus.log("Freeze-frame shown until the first fresh frame")
    }

    private fun hideFreezeFrame() {
        ui.removeCallbacks(hideFreeze)
        VideoOutput.onFirstFrame = null
        if (freeze.visibility == View.VISIBLE) LogBus.log("Freeze-frame removed")
        freeze.visibility = View.GONE
        freeze.setImageDrawable(null)
        frozenBitmap?.recycle()
        frozenBitmap = null
    }

    private fun applyImmersive(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(!on)
            window.insetsController?.let {
                if (on) {
                    it.hide(WindowInsets.Type.systemBars())
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                } else {
                    it.show(WindowInsets.Type.systemBars())
                }
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (on) {
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            } else {
                View.SYSTEM_UI_FLAG_VISIBLE
            }
        }
    }
}
