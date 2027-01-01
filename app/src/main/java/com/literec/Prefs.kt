package com.literec

import android.content.Context
import android.content.SharedPreferences
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

class Prefs(ctx: Context) {
    private val sp: SharedPreferences =
        ctx.applicationContext.getSharedPreferences("prefs", Context.MODE_PRIVATE)

    private inner class P<T : Any>(val key: String, val def: T) : ReadWriteProperty<Any?, T> {
        @Suppress("UNCHECKED_CAST")
        override fun getValue(thisRef: Any?, property: KProperty<*>): T = when (def) {
            is Int -> sp.getInt(key, def) as T
            is Boolean -> sp.getBoolean(key, def) as T
            is String -> (sp.getString(key, def) ?: def) as T
            else -> def
        }

        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
            val e = sp.edit()
            when (value) {
                is Int -> e.putInt(key, value)
                is Boolean -> e.putBoolean(key, value)
                is String -> e.putString(key, value)
            }
            e.apply()
        }
    }

    // Last used sources (also used by the Quick Settings tile)
    var screen by P("screen", true)
    var sys by P("sys", true)
    var mic by P("mic", false)

    // Video (default hardware H.264; "prefer_hevc" smoothly migrates legacy installs to H.264)
    var resolution by P("resolution", 1080)   // short side in px; 0 = native
    var fps by P("fps", 60)
    var bitrateMbps by P("bitrate", 25)       // 0 = auto
    var hevc by P("prefer_hevc", AndroidCompatPolicy.DEFAULT_PREFER_HEVC)
    var orientation by P("orientation", 0)    // 0 auto, 1 portrait, 2 landscape

    // Audio
    var sampleRate by P("rate", 48000)
    var audioKbps by P("akbps", 192)
    var sysGain by P("sysgain", 100)
    var micGain by P("micgain", 100)

    // Behaviour
    var countdown by P("countdown", 0)
    var pattern by P("pattern", "REC_{date}_{time}")
    var persistentOverlay by P("persistent_overlay", false)
    var notificationsConsidered by P("notifications_considered", false)
    var notificationPermissionRequested by P("notification_permission_requested", false)
    var overlayConsidered by P("overlay_considered", false)
    var controlMode by P("control_mode", ControlModePolicy.MODE_FLOATING)
    var autoSplitMode by P("auto_split_mode", SegmentSplitPolicy.MODE_SIZE_3_5_GB)
    var autoDnd by P("auto_dnd", false)
    var dndRestoreFilter by P("dnd_restore_filter", -1)

    internal data class OverlayDock(
        val x: Int, val y: Int, val width: Int, val height: Int,
        val right: Boolean, val yPermille: Int
    )

    internal fun overlayDock(): OverlayDock = OverlayDock(
        sp.getInt("overlay_x", -1), sp.getInt("overlay_y", -1),
        sp.getInt("overlay_display_width", -1), sp.getInt("overlay_display_height", -1),
        sp.getBoolean("overlay_right", false), sp.getInt("overlay_height_permille", 420)
    )

    internal fun rememberOverlayDock(dock: OverlayDock) {
        sp.edit()
            .putInt("overlay_x", dock.x)
            .putInt("overlay_y", dock.y)
            .putInt("overlay_display_width", dock.width)
            .putInt("overlay_display_height", dock.height)
            .putBoolean("overlay_right", dock.right)
            .putInt("overlay_height_permille", dock.yPermille)
            .apply()
    }

    // Storage ("" = default MediaStore folders)
    var tree by P("tree", "")

    // Library
    var sortKey by P("sort", 0)               // 0 date, 1 size, 2 duration

    // Interface size in percent, and Android 14+ single-app capture opt-in (default false = entire screen)
    var uiScale by P("uiscale", 125)
    var allowSingleAppCapture by P("allow_single_app_capture", AndroidCompatPolicy.DEFAULT_ALLOW_SINGLE_APP_CAPTURE)
}
