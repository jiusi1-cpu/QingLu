package com.literec

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import java.text.NumberFormat
import kotlin.math.min

class SettingsActivity : Activity() {
    companion object {
        const val RC_TREE = 51
        const val RC_NOTIFICATION = 52
    }

    private lateinit var p: Prefs
    private lateinit var box: LinearLayout
    private var awaitingDndGrant = false
    private var awaitingOverlayGrant = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.init(this)
        p = Prefs(this)
        awaitingDndGrant = savedInstanceState?.getBoolean("awaitingDndGrant") == true
        awaitingOverlayGrant = savedInstanceState?.getBoolean("awaitingOverlayGrant") == true
        box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        Ui.applyInsets(box, Ui.dp(this, 16))
        val sv = ScrollView(this)
        sv.addView(box, ViewGroup.LayoutParams(-1, -2))
        setContentView(sv)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("awaitingDndGrant", awaitingDndGrant)
        outState.putBoolean("awaitingOverlayGrant", awaitingOverlayGrant)
    }

    override fun onResume() {
        super.onResume()
        val nm = getSystemService(NotificationManager::class.java)
        if (awaitingDndGrant) {
            awaitingDndGrant = false
            if (nm?.isNotificationPolicyAccessGranted == true) {
                p.autoDnd = true
            }
        } else if (p.autoDnd && nm?.isNotificationPolicyAccessGranted != true) {
            p.autoDnd = false
        }
        if (awaitingOverlayGrant) {
            awaitingOverlayGrant = false
            if (Settings.canDrawOverlays(this)) {
                FloatingOverlayService.enable(this)
            }
        }
        render()
    }

    // ------------------------------------------------------------------ builders

    private fun header(t: String) {
        box.addView(Ui.text(this, t, 15f, bold = true).apply { setTextColor(Ui.ACCENT) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.sz(this@SettingsActivity, 22) })
    }

    private fun ripple(v: LinearLayout) {
        val ta = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        v.background = ta.getDrawable(0)
        ta.recycle()
    }

    private fun row(title: String, value: String, click: () -> Unit) {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Ui.sz(this@SettingsActivity, 14), 0, Ui.sz(this@SettingsActivity, 14))
            addView(Ui.text(this@SettingsActivity, title, 18f))
            addView(Ui.text(this@SettingsActivity, value, 15f, secondary = true))
            setOnClickListener { click() }
        }
        ripple(r)
        box.addView(r, LinearLayout.LayoutParams(-1, -2))
    }

    private fun switchRow(
        title: String,
        sub: String,
        on: Boolean,
        enabled: Boolean = true,
        set: (Boolean) -> Unit
    ) {
        val sw = Switch(this).apply {
            isChecked = on && enabled
            isEnabled = enabled
            scaleX = Ui.scale; scaleY = Ui.scale
            if (enabled) setOnCheckedChangeListener { _, v -> set(v) }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(Ui.text(this@SettingsActivity, title, 18f))
            addView(Ui.text(this@SettingsActivity, sub, 15f, secondary = true))
        }
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.45f
            setPadding(0, Ui.sz(this@SettingsActivity, 14), 0, Ui.sz(this@SettingsActivity, 14))
            addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            addView(sw, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.sz(this@SettingsActivity, 12); marginEnd = Ui.sz(this@SettingsActivity, 8) })
            if (enabled) setOnClickListener { sw.toggle() }
        }
        if (enabled) ripple(r)
        box.addView(r, LinearLayout.LayoutParams(-1, -2))
    }

    private fun choose(title: String, labels: List<String>, cur: Int, pick: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), cur) { d, i -> pick(i); d.dismiss(); render() }
            .setNegativeButton(getString(R.string.monitor_cancel), null).show()
    }

    private fun <T> pickRow(title: String, opts: List<Pair<T, String>>, cur: T, set: (T) -> Unit) {
        val idx = opts.indexOfFirst { it.first == cur }
        row(title, if (idx >= 0) opts[idx].second else opts.firstOrNull()?.second ?: "-") {
            choose(title, opts.map { it.second }, idx) { set(opts[it].first) }
        }
    }

    // ------------------------------------------------------------------ content

    private fun codecMime() = if (p.hevc && Caps.video(Caps.HEVC) != null) Caps.HEVC else Caps.AVC

    private fun resOptions(): List<Pair<Int, String>> {
        val n = Caps.screenSize(this)
        val ns = min(n.x, n.y)
        val v = Caps.video(codecMime())
        val caps = DeviceRecordingCapabilities.get(this, includeHevc = p.hevc)
        val (nw, nh) = Caps.size(n, 0, p.orientation, v)
        val out = ArrayList<Pair<Int, String>>()
        out.add(0 to getString(R.string.settings_native_resolution, nw, nh))
        listOf(2160 to "4K", 1440 to "2K (1440p)", 1080 to "1080p", 720 to "720p", 480 to "480p").forEach { (s, l) ->
            if (s <= ns || s == p.resolution) {
                val (w, h) = Caps.size(n, s, p.orientation, v)
                if (s == p.resolution || caps.isSizeAndRateSupported(w, h, 60)) {
                    out.add(s to getString(R.string.settings_resolution_size, l, w, h))
                }
            }
        }
        return out
    }

    private fun fpsOptions(): List<Pair<Int, String>> {
        val n = Caps.screenSize(this)
        val v = Caps.video(codecMime())
        val caps = DeviceRecordingCapabilities.get(this, includeHevc = p.hevc)
        val (w, h) = Caps.size(n, p.resolution, p.orientation, v)
        val ok = (listOf(30) + DeviceRecordingCapabilities.FPS_PRESETS).filter { f ->
            f == 30 || (DeviceRecordingCapabilities.isRefreshRateSupported(f, caps.maxDisplayRefreshRate) &&
                caps.isSizeAndRateSupported(w, h, f))
        }
        return (if (ok.isEmpty()) listOf(30) else ok).map { it to getString(R.string.settings_fps_value, it) }
    }

    private fun bitrateLabel(): String {
        if (p.bitrateMbps > 0) return bitrateEstimate(p.bitrateMbps)
        val c = Caps.candidates(this, p).firstOrNull() ?: return getString(R.string.monitor_auto)
        val mbps = c.bitrate / 1_000_000.0
        return getString(R.string.settings_auto_bitrate_size, mbps, mbps * 60 / 8)
    }

    private fun bitrateEstimate(mbps: Int) = getString(R.string.settings_bitrate_size, mbps, mbps * 60 / 8)

    private fun delayLabel(seconds: Int) = if (seconds <= 0) getString(R.string.settings_delay_off)
        else getString(R.string.settings_delay_seconds, seconds)

    private fun render() {
        box.removeAllViews()
        box.addView(Ui.text(this, getString(R.string.settings_title), 30f, bold = true))

        header(getString(R.string.settings_interface))
        pickRow(getString(R.string.settings_ui_size), listOf(100 to getString(R.string.settings_size_normal), 125 to getString(R.string.settings_size_large), 150 to getString(R.string.settings_size_extra_large), 175 to getString(R.string.settings_size_huge)), p.uiScale) {
            p.uiScale = it
            Ui.scale = it / 100f
        }

        header(getString(R.string.settings_video))
        val hevcSupported = Caps.video(Caps.HEVC) != null
        val effectiveHevc = AndroidCompatPolicy.resolveEffectiveHevc(p.hevc, hevcSupported)
        if (p.hevc != effectiveHevc) p.hevc = effectiveHevc
        val caps = DeviceRecordingCapabilities.get(this, includeHevc = effectiveHevc)
        pickRow(getString(R.string.settings_resolution), resOptions(), p.resolution) {
            p.resolution = it
            val allowedFps = caps.enabledFrameRates(it)
            if (p.fps != 30 && p.fps !in allowedFps) {
                p.fps = allowedFps.lastOrNull { f -> f <= p.fps } ?: allowedFps.first()
            }
        }
        pickRow(getString(R.string.monitor_fps), fpsOptions(), p.fps) { p.fps = it }
        val brs = listOf(0, 2, 4, 8, 12, 15, 16, 24, 25, 32, 40, 48, 60, 64, 80, 100).filter {
            it == 0 || it == p.bitrateMbps || DeviceRecordingCapabilities.isBitrateSupported(it, caps.maxHardwareBitrateBps)
        }
        row(getString(R.string.monitor_bitrate), bitrateLabel()) {
            choose(getString(R.string.monitor_bitrate), brs.map { if (it == 0) getString(R.string.monitor_auto) else bitrateEstimate(it) }, brs.indexOf(p.bitrateMbps)) { p.bitrateMbps = brs[it] }
        }
        val hevcSubtitle = if (hevcSupported) {
            getString(R.string.settings_hevc_switch_hint)
        } else {
            getString(R.string.settings_encoder_missing, "HEVC (H.265)")
        }
        switchRow(
            title = getString(R.string.settings_hevc_switch),
            sub = hevcSubtitle,
            on = effectiveHevc,
            enabled = hevcSupported
        ) { useHevc ->
            p.hevc = useHevc
            val updatedCaps = DeviceRecordingCapabilities.get(this, includeHevc = useHevc)
            val resolved = updatedCaps.resolvePresetSelection(p.resolution, p.fps, p.bitrateMbps)
            if (p.resolution in DeviceRecordingCapabilities.RESOLUTION_PRESETS) p.resolution = resolved.resolution
            if (p.fps != 30) p.fps = resolved.fps
            if (p.bitrateMbps != 0 && !DeviceRecordingCapabilities.isBitrateSupported(p.bitrateMbps, updatedCaps.maxHardwareBitrateBps)) {
                p.bitrateMbps = resolved.bitrateMbps
            }
            render()
        }
        pickRow(getString(R.string.settings_orientation), listOf(0 to getString(R.string.settings_orientation_auto), 1 to getString(R.string.settings_portrait), 2 to getString(R.string.settings_landscape)), p.orientation) { p.orientation = it }

        header(getString(R.string.monitor_audio))
        val numberFormat = NumberFormat.getNumberInstance(resources.configuration.locales[0])
        val sampleRates = listOf(44100, 48000).map {
            it to getString(R.string.settings_sample_khz, numberFormat.format(it / 1000.0))
        }
        val audioBitrates = listOf(96, 128, 192, 256).map { it to getString(R.string.settings_audio_kbps, it) }
        pickRow(getString(R.string.settings_sample_rate), sampleRates, p.sampleRate) { p.sampleRate = it }
        pickRow(getString(R.string.settings_audio_bitrate), audioBitrates, p.audioKbps) { p.audioKbps = it }
        val gains = listOf(25, 50, 75, 100, 125, 150, 200).map { it to getString(R.string.settings_volume_percent, it) }
        if (Platform.playbackCapture) pickRow(getString(R.string.settings_system_volume), gains, p.sysGain) { p.sysGain = it }
        pickRow(getString(R.string.settings_mic_volume), gains, p.micGain) { p.micGain = it }

        header(getString(R.string.settings_start_stop))
        pickRow(
            getString(R.string.settings_control_mode),
            listOf(
                ControlModePolicy.MODE_FLOATING to getString(R.string.settings_control_floating),
                ControlModePolicy.MODE_NOTIFICATION_HIDDEN to getString(R.string.settings_control_notification)
            ),
            p.controlMode
        ) { mode ->
            p.controlMode = mode
            val directive = ControlModePolicy.resolveModeSelection(
                controlMode = mode,
                canDrawOverlays = Settings.canDrawOverlays(this),
                fromUser = true,
                recorderState = RecState.s
            )
            if (directive.stopAllOverlays) {
                awaitingOverlayGrant = false
                FloatingOverlayService.disable(this)
            } else if (directive.hideRecordingOverlayWindow) {
                FloatingOverlayService.hideWindowImmediately()
            }
            if (directive.enablePersistentOverlay) {
                FloatingOverlayService.enable(this)
            }
            if (directive.promptOverlayPermission) {
                p.overlayConsidered = true
                awaitingOverlayGrant = Platform.openSettings(this, Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
            }
            if (directive.checkNotificationPermission) {
                when (Platform.evaluateNotificationControl(this, p)) {
                    ControlModePolicy.NotificationCheckAction.READY -> Unit
                    ControlModePolicy.NotificationCheckAction.REQUEST_RUNTIME_PERMISSION -> {
                        p.notificationsConsidered = true
                        p.notificationPermissionRequested = true
                        try {
                            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), RC_NOTIFICATION)
                        } catch (_: RuntimeException) {
                            Platform.showNotificationRequiredDialog(this)
                        }
                    }
                    ControlModePolicy.NotificationCheckAction.OPEN_NOTIFICATION_SETTINGS -> {
                        Platform.showNotificationRequiredDialog(this)
                    }
                }
            }
        }
        row(getString(R.string.settings_delay), delayLabel(p.countdown) + "\n" + getString(R.string.settings_delay_hint)) { pickDelay() }
        val nm = getSystemService(NotificationManager::class.java)
        switchRow(
            getString(R.string.settings_auto_dnd),
            getString(R.string.settings_auto_dnd_hint),
            p.autoDnd && nm?.isNotificationPolicyAccessGranted == true
        ) { enabled ->
            if (!enabled) {
                p.autoDnd = false
            } else if (nm?.isNotificationPolicyAccessGranted == true) {
                p.autoDnd = true
            } else {
                p.autoDnd = false
                render()
                AlertDialog.Builder(this)
                    .setTitle(R.string.settings_auto_dnd)
                    .setMessage(R.string.settings_auto_dnd_permission_hint)
                    .setPositiveButton(R.string.compat_system_settings) { _, _ ->
                        awaitingDndGrant = Platform.openSettings(this, Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                    }
                    .setNegativeButton(R.string.monitor_cancel) { _, _ -> render() }
                    .setOnCancelListener { render() }
                    .show()
            }
        }

        header(getString(R.string.settings_capture_permission))
        if (Build.VERSION.SDK_INT >= 34) {
            switchRow(
                title = getString(R.string.settings_allow_single_app),
                sub = getString(R.string.settings_allow_single_app_hint),
                on = p.allowSingleAppCapture
            ) { p.allowSingleAppCapture = it }
        }
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryStatus = if (power.isIgnoringBatteryOptimizations(packageName)) R.string.compat_battery_ignored
            else R.string.compat_battery_manage
        row(getString(R.string.compat_battery_title), getString(batteryStatus)) {
            Platform.openSettings(this, Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        }

        header(getString(R.string.settings_files))
        pickRow(
            getString(R.string.settings_auto_split),
            listOf(
                SegmentSplitPolicy.MODE_SIZE_3_5_GB to getString(R.string.settings_split_3_5_gb),
                SegmentSplitPolicy.MODE_DURATION_15_MIN to getString(R.string.settings_split_15_min),
                SegmentSplitPolicy.MODE_DURATION_30_MIN to getString(R.string.settings_split_30_min),
                SegmentSplitPolicy.MODE_OFF to getString(R.string.settings_split_off)
            ),
            p.autoSplitMode
        ) { p.autoSplitMode = it }
        row(getString(R.string.settings_file_name), getString(R.string.settings_file_pattern, p.pattern)) { editPattern() }
        val loc = if (p.tree.isEmpty()) getString(R.string.settings_default_paths, Folders.VIDEO_REL, Folders.AUDIO_REL)
        else Folders.pretty(this, Uri.parse(p.tree))
        row(getString(R.string.settings_location), loc) {
            AlertDialog.Builder(this).setTitle(getString(R.string.settings_location))
                .setItems(arrayOf(getString(R.string.settings_choose_folder), getString(R.string.settings_use_default))) { _, i ->
                    if (i == 0) {
                        startActivityForResult(
                            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                            ), RC_TREE
                        )
                    } else {
                        releaseOldTree(null)
                        p.tree = ""
                        render()
                    }
                }.show()
        }

        header(getString(R.string.settings_device))
        val capabilities = Caps.describe(this) + "\n\n" + getString(R.string.settings_resolution_hint)
        box.addView(Ui.text(this, capabilities, 14f, secondary = true))
    }

    private fun pickDelay() {
        val vals = listOf(0, 1, 2, 3, 5, 10, 15, 30)
        val labels = vals.map { delayLabel(it) } + getString(R.string.settings_delay_custom)
        val cur = vals.indexOf(p.countdown).let { if (it < 0) vals.size else it }
        AlertDialog.Builder(this).setTitle(getString(R.string.settings_delay))
            .setSingleChoiceItems(labels.toTypedArray(), cur) { d, i ->
                d.dismiss()
                if (i < vals.size) { p.countdown = vals[i]; render() } else customDelay()
            }
            .setNegativeButton(getString(R.string.monitor_cancel), null).show()
    }

    private fun customDelay() {
        val et = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(getString(R.string.settings_integer, p.countdown))
            setSelection(text.length)
        }
        AlertDialog.Builder(this).setTitle(getString(R.string.settings_delay_title))
            .setMessage(getString(R.string.settings_delay_range))
            .setView(et)
            .setPositiveButton(getString(R.string.action_save)) { _, _ ->
                val n = et.text.toString().toIntOrNull()
                if (n == null || n < 0 || n > 300) Ui.toast(this, getString(R.string.settings_delay_range))
                else p.countdown = n
                render()
            }
            .setNegativeButton(getString(R.string.monitor_cancel), null).show()
    }

    private fun editPattern() {
        val et = EditText(this).apply { setText(p.pattern); setSingleLine() }
        AlertDialog.Builder(this).setTitle(getString(R.string.settings_file_name))
            .setMessage(getString(R.string.settings_file_pattern_hint))
            .setView(et)
            .setPositiveButton(getString(R.string.action_save)) { _, _ -> p.pattern = et.text.toString().ifBlank { "REC_{date}_{time}" }; render() }
            .setNegativeButton(getString(R.string.monitor_cancel), null).show()
    }

    private fun releaseOldTree(keep: Uri?) {
        if (p.tree.isEmpty()) return
        val old = Uri.parse(p.tree)
        if (old == keep) return
        try {
            contentResolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: Exception) { }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RC_TREE || resultCode != RESULT_OK) return
        val u = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (e: Exception) {
            Ui.toast(this, getString(R.string.settings_folder_unavailable))
            return
        }
        releaseOldTree(u)
        p.tree = u.toString()
        render()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RC_NOTIFICATION && !ControlModePolicy.isFloatingAllowed(p.controlMode) &&
            !Platform.isNotificationControlReady(this)
        ) {
            Platform.showNotificationRequiredDialog(this)
        }
    }
}
