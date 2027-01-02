package com.literec

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.PopupMenu
import android.widget.TextView
import com.literec.compress.VideoCompressActivity

class MainActivity : Activity() {
    private companion object {
        const val NOTIFICATION_MODE_REQUEST = 44
    }

    private val frameRates = DeviceRecordingCapabilities.FPS_PRESETS
    private val bitrates = DeviceRecordingCapabilities.BITRATE_PRESETS_MBPS
    private val resolutions = DeviceRecordingCapabilities.RESOLUTION_PRESETS
    private val controlModes = listOf(
        ControlModePolicy.MODE_FLOATING,
        ControlModePolicy.MODE_NOTIFICATION_HIDDEN
    )
    private val hevcCaps by lazy { Caps.video(Caps.HEVC) }
    private val avcCaps by lazy { Caps.video(Caps.AVC) }
    private val microphoneIndex = if (Platform.playbackCapture) 1 else 0

    private lateinit var prefs: Prefs
    private lateinit var aurora: AuroraBackgroundView
    private lateinit var record: GlassRecordButton
    private lateinit var mark: Button
    private lateinit var quality: TextView
    private lateinit var detail: TextView
    private lateinit var capabilityHint: TextView
    private lateinit var resolution: GlassSegmentedControl
    private lateinit var fps: GlassSegmentedControl
    private lateinit var bitrate: GlassSegmentedControl
    private lateinit var audio: GlassSegmentedControl
    private lateinit var controlMode: GlassSegmentedControl
    private lateinit var compressEntry: View
    private lateinit var segments: List<GlassSegmentedControl>
    private lateinit var pressable: List<View>

    private var requestedSize = 0 to 0
    private var awaitingOverlayGrant = false
    private var pendingStartAfterNotifyGrant = false
    private var resumed = false
    private var displayedTarget = ""
    private var displayedResolution = ""
    private var summaryAnimation: ValueAnimator? = null
    private var bloomActive = false

    private val main = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (!resumed || RecState.s != RecState.S.RECORDING) return
            val elapsed = RecState.elapsed().coerceAtLeast(0L)
            renderDetail(RecState.S.RECORDING, elapsed)
            main.postDelayed(this, 1_000L - elapsed % 1_000L)
        }
    }
    private val listener = Runnable { if (resumed) render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        awaitingOverlayGrant = savedInstanceState?.getBoolean("overlayGrant") == true
        pendingStartAfterNotifyGrant = savedInstanceState?.getBoolean("pendingStartAfterNotify") == true
        Ui.edgeToEdge(window)
        setContentView(R.layout.activity_monitor)
        Ui.applyInsets(
            findViewById(R.id.monitor_scroll),
            0,
            findViewById(R.id.monitor_root),
            extraTop = Ui.dp(this, 8)
        )
        showInstalledVersion()

        aurora = findViewById(R.id.aurora_background)
        record = findViewById(R.id.monitor_record)
        mark = findViewById(R.id.monitor_highlight)
        quality = findViewById(R.id.monitor_quality)
        detail = findViewById(R.id.monitor_detail)
        capabilityHint = findViewById(R.id.monitor_capability_hint)
        resolution = findViewById(R.id.monitor_resolution_group)
        fps = findViewById(R.id.monitor_fps_group)
        bitrate = findViewById(R.id.monitor_bitrate_group)
        audio = findViewById(R.id.monitor_audio_group)
        controlMode = findViewById(R.id.monitor_control_mode_group)
        compressEntry = findViewById(R.id.monitor_compress_entry)
        segments = listOf(resolution, fps, bitrate, audio, controlMode)
        applyGlass()
        bindSegments()

        record.setOnClickListener {
            GlassMotion.confirm(it)
            recordOrStop()
        }
        mark.setOnClickListener {
            if (RecState.s == RecState.S.RECORDING) {
                GlassMotion.confirm(it)
                send(RecorderService.ACTION_MARK)
            }
        }
        compressEntry.setOnClickListener {
            if (RecState.s == RecState.S.IDLE && !RecState.consentInFlight) {
                GlassMotion.confirm(it)
                startActivity(Intent(this, VideoCompressActivity::class.java))
            }
        }
        val more = findViewById<View>(R.id.monitor_more)
        more.setOnClickListener { showMenu(it) }
        pressable = listOf(record, mark, more, compressEntry)
        for (view in pressable) GlassMotion.attach(view, { resumed })
    }

    @Suppress("DEPRECATION")
    private fun showInstalledVersion() {
        val badge = findViewById<TextView>(R.id.monitor_version)
        val version = try {
            val info = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                packageManager.getPackageInfo(packageName, 0)
            }
            info.versionName
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        if (version.isNullOrBlank()) badge.visibility = View.GONE
        else badge.text = getString(R.string.monitor_version_format, version)
    }

    private fun applyGlass() {
        val density = resources.displayMetrics.density
        for (id in intArrayOf(R.id.monitor_record_card, R.id.monitor_control_card)) {
            findViewById<View>(id).foreground = GlassRimDrawable(26f * density, density)
        }
    }

    private fun setBloom(active: Boolean) {
        if (Build.VERSION.SDK_INT >= 31 && bloomActive != active) {
            bloomActive = active
            val radius = 12f * resources.displayMetrics.density
            findViewById<View>(R.id.glass_record_bloom).setRenderEffect(if (active)
                RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.DECAL)
                else null
            )
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        setBloom(true)
        RecState.listeners.add(listener)
        record.setMotionActive(true)
        for (segment in segments) segment.setMotionActive(true)
        syncCapabilitiesAndSelections(animateDowngrade = false)
        audio.setSelection(if (prefs.mic) microphoneIndex else 1 - microphoneIndex)

        if (RecState.s == RecState.S.IDLE && prefs.dndRestoreFilter != -1) {
            val savedFilter = prefs.dndRestoreFilter
            prefs.dndRestoreFilter = -1
            val nm = getSystemService(NotificationManager::class.java)
            if (nm?.isNotificationPolicyAccessGranted == true) {
                runCatching { nm.setInterruptionFilter(savedFilter) }
            }
        }

        syncControlModeSelection()
        val allowed = Settings.canDrawOverlays(this)
        val directive = ControlModePolicy.resolveModeSelection(
            controlMode = prefs.controlMode,
            canDrawOverlays = allowed,
            fromUser = false,
            recorderState = RecState.s
        )
        awaitingOverlayGrant = false
        if (directive.stopAllOverlays) {
            FloatingOverlayService.disable(this)
        } else if (directive.hideRecordingOverlayWindow) {
            FloatingOverlayService.hideWindowImmediately()
        } else if (directive.enablePersistentOverlay) {
            enableOverlay()
        }
        render()
    }

    override fun onPause() {
        freezeUi()
        super.onPause()
    }

    override fun onStop() {
        freezeUi()
        trimUiGraphics()
        super.onStop()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!resumed && level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) trimUiGraphics()
    }

    private fun trimUiGraphics() {
        setBloom(false)
        if (::aurora.isInitialized) aurora.trimGraphics()
        if (::record.isInitialized) record.trimGraphics()
    }

    private fun freezeUi() {
        if (!resumed) return
        resumed = false
        RecState.listeners.remove(listener)
        main.removeCallbacks(tick)
        aurora.setMotionActive(false)
        record.setMotionActive(false)
        for (segment in segments) segment.setMotionActive(false)
        findViewById<View>(R.id.monitor_root).cancelPendingInputEvents()
        for (view in pressable) GlassMotion.reset(view)
        summaryAnimation?.cancel()
        summaryAnimation = null
        quality.alpha = 1f
        quality.translationY = 0f
        quality.text = displayedTarget
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("overlayGrant", awaitingOverlayGrant)
        outState.putBoolean("pendingStartAfterNotify", pendingStartAfterNotifyGrant)
    }

    private fun bindSegments() {
        resolution.setOptions(listOf(
            R.string.monitor_resolution_1080, R.string.monitor_resolution_1440, R.string.monitor_resolution_native
        ).map(::getText), false)
        fps.setOptions(
            listOf(
                R.string.monitor_fps_60, R.string.monitor_fps_90, R.string.monitor_fps_120,
                R.string.monitor_fps_144, R.string.monitor_fps_165, R.string.monitor_fps_185
            ).map(::getText),
            monospace = true,
            descriptions = frameRates.map { getString(R.string.settings_fps_value, it) }
        )
        bitrate.setOptions(
            listOf(
                R.string.monitor_bitrate_15, R.string.monitor_bitrate_25, R.string.monitor_bitrate_40,
                R.string.monitor_bitrate_60, R.string.monitor_bitrate_80, R.string.monitor_bitrate_100
            ).map(::getText),
            monospace = true,
            descriptions = bitrates.map { getString(R.string.monitor_mbps, it.toString()) }
        )
        val audioOptions = if (Platform.playbackCapture) listOf(R.string.monitor_audio_internal, R.string.monitor_audio_dual)
            else listOf(R.string.compat_audio_mic, R.string.compat_audio_mute)
        audio.setOptions(audioOptions.map(::getText), false)
        controlMode.setOptions(
            listOf(R.string.monitor_control_floating, R.string.monitor_control_notification).map(::getText),
            false
        )
        resolution.onSelectionChanged = {
            prefs.resolution = resolutions[it]
            syncCapabilitiesAndSelections(animateDowngrade = true)
            render(animateSummary = true)
        }
        fps.onSelectionChanged = { prefs.fps = frameRates[it]; render(animateSummary = true) }
        bitrate.onSelectionChanged = { prefs.bitrateMbps = bitrates[it]; render(animateSummary = true) }
        audio.onSelectionChanged = { prefs.mic = it == microphoneIndex }
        controlMode.onSelectionChanged = { applyControlMode(controlModes[it], fromUser = true) }
    }

    private fun syncCapabilitiesAndSelections(animateDowngrade: Boolean) {
        val effectiveHevc = AndroidCompatPolicy.resolveEffectiveHevc(prefs.hevc, hevcCaps != null)
        if (prefs.hevc != effectiveHevc) prefs.hevc = effectiveHevc
        val caps = DeviceRecordingCapabilities.get(this, includeHevc = effectiveHevc)
        val keepCustomRes = prefs.resolution !in resolutions &&
            prefs.resolution in listOf(480, 720, 2160) &&
            caps.isResolutionSupported(prefs.resolution)
        val keepCustomFps = prefs.fps == 30
        val keepAutoBitrate = prefs.bitrateMbps == 0

        val initialResolved = caps.resolvePresetSelection(prefs.resolution, prefs.fps, prefs.bitrateMbps)
        if (!keepCustomRes && prefs.resolution != initialResolved.resolution) {
            prefs.resolution = initialResolved.resolution
        }

        val activeFpsList = caps.enabledFrameRates(prefs.resolution)
        if (!keepCustomFps && prefs.fps !in activeFpsList) {
            prefs.fps = activeFpsList.lastOrNull { it <= prefs.fps } ?: activeFpsList.first()
        }

        val activeBitrates = caps.enabledBitratesMbps()
        if (!keepAutoBitrate && prefs.bitrateMbps !in activeBitrates) {
            val withinHardwareCap = prefs.bitrateMbps > 0 &&
                prefs.bitrateMbps !in bitrates &&
                DeviceRecordingCapabilities.isBitrateSupported(prefs.bitrateMbps, caps.maxHardwareBitrateBps)
            if (!withinHardwareCap) {
                prefs.bitrateMbps = activeBitrates.lastOrNull { it <= prefs.bitrateMbps } ?: activeBitrates.first()
            }
        }

        resolution.setEnabledStates(caps.resolutionOptionStates())
        fps.setEnabledStates(caps.fpsOptionStates(prefs.resolution))
        bitrate.setEnabledStates(caps.bitrateOptionStates())

        resolution.setSelection(resolutions.indexOf(prefs.resolution), animate = animateDowngrade)
        fps.setSelection(frameRates.indexOf(prefs.fps), animate = animateDowngrade)
        bitrate.setSelection(bitrates.indexOf(prefs.bitrateMbps), animate = animateDowngrade)

        capabilityHint.text = getString(
            R.string.monitor_capability_hint,
            caps.nativeWidth,
            caps.nativeHeight,
            caps.displayRefreshRateRoundedHz,
            caps.maxHardwareBitrateMbps
        )
        updateRequestedSize()
    }

    private fun updateRequestedSize() {
        val effectiveHevc = AndroidCompatPolicy.resolveEffectiveHevc(prefs.hevc, hevcCaps != null)
        val caps = (if (effectiveHevc) hevcCaps else null) ?: avcCaps
        requestedSize = Caps.size(Caps.screenSize(this), prefs.resolution, prefs.orientation, caps)
    }

    private fun recordOrStop() {
        when (RecState.s) {
            RecState.S.IDLE -> if (!RecState.consentInFlight) {
                if (ControlModePolicy.shouldBlockStartForMissingNotification(
                        prefs.controlMode,
                        Platform.isNotificationControlReady(this)
                    )
                ) {
                    ensureNotificationControl(startAfterGrant = true)
                    return
                }
                startActivity(ProjectionTrampolineActivity.intent(this, skipCountdown = false))
            }
            RecState.S.COUNTDOWN, RecState.S.RECORDING, RecState.S.PAUSED -> send(RecorderService.ACTION_STOP)
            RecState.S.SAVING -> Unit
        }
    }

    private fun send(action: String) {
        startService(Intent(this, RecorderService::class.java).setAction(action))
    }

    private fun applyControlMode(mode: Int, fromUser: Boolean) {
        prefs.controlMode = mode
        val directive = ControlModePolicy.resolveModeSelection(
            controlMode = mode,
            canDrawOverlays = Settings.canDrawOverlays(this),
            fromUser = fromUser,
            recorderState = RecState.s
        )
        if (directive.stopAllOverlays) {
            awaitingOverlayGrant = false
            FloatingOverlayService.disable(this)
        } else if (directive.hideRecordingOverlayWindow) {
            FloatingOverlayService.hideWindowImmediately()
        }
        if (directive.enablePersistentOverlay) {
            enableOverlay()
        }
        if (directive.promptOverlayPermission) {
            promptOverlayPermission()
        }
        if (directive.checkNotificationPermission) {
            ensureNotificationControl(startAfterGrant = false)
        }
    }

    private fun promptOverlayPermission() {
        AlertDialog.Builder(this)
            .setTitle(R.string.glass_overlay_setting)
            .setMessage(R.string.glass_overlay_permission_hint)
            .setPositiveButton(R.string.compat_system_settings) { _, _ ->
                awaitingOverlayGrant = Platform.openSettings(this, Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun ensureNotificationControl(startAfterGrant: Boolean): Boolean {
        return when (Platform.evaluateNotificationControl(this, prefs)) {
            ControlModePolicy.NotificationCheckAction.READY -> true
            ControlModePolicy.NotificationCheckAction.REQUEST_RUNTIME_PERMISSION -> {
                pendingStartAfterNotifyGrant = startAfterGrant
                prefs.notificationsConsidered = true
                prefs.notificationPermissionRequested = true
                try {
                    requestPermissions(
                        arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                        NOTIFICATION_MODE_REQUEST
                    )
                } catch (_: RuntimeException) {
                    pendingStartAfterNotifyGrant = false
                    Platform.showNotificationRequiredDialog(this)
                }
                false
            }
            ControlModePolicy.NotificationCheckAction.OPEN_NOTIFICATION_SETTINGS -> {
                pendingStartAfterNotifyGrant = false
                Platform.showNotificationRequiredDialog(this)
                false
            }
        }
    }

    private fun enableOverlay() {
        if (!FloatingOverlayService.enable(this)) {
            Ui.toast(this, getString(R.string.glass_overlay_start_failed))
        }
    }

    private fun syncControlModeSelection() {
        val index = if (prefs.controlMode == ControlModePolicy.MODE_NOTIFICATION_HIDDEN) 1 else 0
        controlMode.setSelection(index, animate = false)
    }

    private fun showMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(R.string.monitor_library).setOnMenuItemClickListener {
            startActivity(Intent(this, LibraryActivity::class.java))
            true
        }
        popup.menu.add(R.string.monitor_settings).setOnMenuItemClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
            true
        }
        val state = RecState.s
        if (state == RecState.S.RECORDING || state == RecState.S.PAUSED) {
            val paused = state == RecState.S.PAUSED
            popup.menu.add(if (paused) R.string.monitor_resume else R.string.monitor_pause).setOnMenuItemClickListener {
                send(if (paused) RecorderService.ACTION_RESUME else RecorderService.ACTION_PAUSE)
                true
            }
        }
        if (state == RecState.S.IDLE) RecState.lastUri?.let { uri ->
            popup.menu.add(R.string.monitor_last_video).setOnMenuItemClickListener {
                startActivity(PlayerActivity.intent(this, uri, RecState.lastVideo, RecState.lastName))
                true
            }
        }
        popup.show()
    }

    private fun render(animateSummary: Boolean = false) {
        val state = RecState.s
        val idle = state == RecState.S.IDLE
        val canConfigure = idle && !RecState.consentInFlight
        for (segment in segments) segment.setInteractionEnabled(canConfigure)
        compressEntry.isEnabled = canConfigure
        compressEntry.alpha = if (canConfigure) 1f else 0.45f
        syncControlModeSelection()

        record.isEnabled = !RecState.consentInFlight && state != RecState.S.SAVING
        val action = when (state) {
            RecState.S.IDLE -> if (RecState.consentInFlight) R.string.monitor_wait else R.string.monitor_record
            RecState.S.COUNTDOWN -> R.string.monitor_cancel
            RecState.S.RECORDING, RecState.S.PAUSED -> R.string.monitor_stop
            RecState.S.SAVING -> R.string.monitor_saving
        }
        record.showRecordingState(!idle, state == RecState.S.RECORDING, getText(action))
        aurora.setMotionActive(resumed && idle && !RecState.consentInFlight)

        mark.isEnabled = state == RecState.S.RECORDING && RecState.videoProfile != null
        mark.text = if (idle) getText(R.string.monitor_mark_ready)
        else getString(R.string.monitor_mark_count, RecState.highlightCount)
        renderQuality(state, animateSummary)

        main.removeCallbacks(tick)
        if (resumed && state == RecState.S.RECORDING) {
            main.postDelayed(tick, 1_000L - RecState.elapsed().coerceAtLeast(0L) % 1_000L)
        }
    }

    private fun renderQuality(state: RecState.S, animate: Boolean) {
        val profile = RecState.videoProfile
        val codec = if (profile != null) profile.candidate.mime == Caps.HEVC else prefs.hevc && hevcCaps != null
        val rate = profile?.candidate?.fps ?: prefs.fps
        val size = profile?.candidate?.let { it.w to it.h } ?: requestedSize
        val bps = profile?.bps ?: (prefs.bitrateMbps * 1_000_000)
        val speed = if (bps == 0) getString(R.string.monitor_auto) else {
            val number = if (bps % 1_000_000 == 0) (bps / 1_000_000).toString()
            else String.format(resources.configuration.locales[0], "%.1f", bps / 1_000_000.0)
            getString(R.string.monitor_mbps, number)
        }
        showSummary(getString(R.string.monitor_quality, if (codec) "HEVC" else "H.264", rate, speed), animate)
        displayedResolution = getString(R.string.monitor_resolution, size.first, size.second)
        renderDetail(state, RecState.elapsed())
    }

    private fun renderDetail(state: RecState.S, elapsed: Long) {
        val status = when (state) {
            RecState.S.COUNTDOWN -> if (RecState.countdown > 0)
                getString(R.string.monitor_countdown, RecState.countdown) else getString(R.string.monitor_wait)
            RecState.S.PAUSED -> getString(R.string.monitor_paused)
            RecState.S.RECORDING, RecState.S.SAVING -> Highlights.clock(elapsed)
            RecState.S.IDLE -> null
        }
        val line = if (status == null) displayedResolution
        else getString(R.string.monitor_detail_pair, displayedResolution, status)
        if (detail.text != line) detail.text = line
    }

    private fun showSummary(next: String, animate: Boolean) {
        if (next == displayedTarget) return
        displayedTarget = next
        summaryAnimation?.cancel()
        if (!animate || !resumed || quality.text.isEmpty() || !GlassMotion.animationsEnabled()) {
            quality.text = next
            quality.alpha = 1f
            quality.translationY = 0f
            return
        }

        val travel = Ui.dp(this, 5).toFloat()
        val startingAlpha = quality.alpha
        val startingY = quality.translationY
        val phase = .37f
        summaryAnimation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 210L
            addUpdateListener {
                val t = it.animatedValue as Float
                if (t < phase) {
                    val p = t / phase
                    quality.translationY = startingY + (-travel - startingY) * p
                    quality.alpha = startingAlpha * (1f - p)
                } else {
                    if (quality.text != next) quality.text = next
                    val p = GlassMotion.settle.getInterpolation((t - phase) / (1f - phase))
                    quality.translationY = travel * (1f - p)
                    quality.alpha = p
                }
            }
            start()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFICATION_MODE_REQUEST) {
            val shouldStart = pendingStartAfterNotifyGrant
            pendingStartAfterNotifyGrant = false
            if (Platform.isNotificationControlReady(this)) {
                if (shouldStart && RecState.s == RecState.S.IDLE && !RecState.consentInFlight) {
                    startActivity(ProjectionTrampolineActivity.intent(this, skipCountdown = false))
                }
            } else if (!ControlModePolicy.isFloatingAllowed(prefs.controlMode)) {
                Platform.showNotificationRequiredDialog(this)
            }
        }
    }
}
