package com.literec

import android.content.Context
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.format.Formatter
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.window.OnBackInvokedDispatcher
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/** Tiny helpers so every screen can be built in code with platform widgets only. */
object Ui {
    const val ACCENT = 0xFFE53935.toInt()

    /** Interface size multiplier (Settings > Interface size). */
    @JvmStatic var scale = 1.25f

    fun init(c: Context) { scale = Prefs(c).uiScale / 100f }

    fun dp(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density).roundToInt()

    /** dp that grows with the interface size. */
    fun sz(c: Context, v: Int): Int = dp(c, (v * scale).roundToInt())

    fun attr(c: Context, a: Int): Int {
        val t = c.obtainStyledAttributes(intArrayOf(a))
        val v = t.getColor(0, Color.GRAY)
        t.recycle()
        return v
    }

    fun text(c: Context, s: CharSequence, sp: Float = 16f, bold: Boolean = false, secondary: Boolean = false): TextView =
        TextView(c).apply {
            text = s
            textSize = sp * scale
            if (bold) typeface = Typeface.DEFAULT_BOLD
            if (secondary) setTextColor(attr(c, android.R.attr.textColorSecondary))
        }

    fun round(c: Context, color: Int, radiusDp: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusDp * c.resources.displayMetrics.density
    }

    fun pill(c: Context, s: String, color: Int = ACCENT): Button = Button(c).apply {
        text = s
        isAllCaps = false
        textSize = 18f * scale
        setTextColor(Color.WHITE)
        background = round(c, color, 32f)
        stateListAnimator = null
        minHeight = sz(c, 58)
        minimumHeight = sz(c, 58)
    }

    /** Compact filled button for dense toolbars. */
    fun small(c: Context, s: String, color: Int = 0xFF546E7A.toInt()): Button = Button(c).apply {
        text = s
        isAllCaps = false
        textSize = 15f * scale
        setTextColor(Color.WHITE)
        background = round(c, color, 24f)
        stateListAnimator = null
        minHeight = sz(c, 46)
        minimumHeight = sz(c, 46)
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(c, 6), 0, dp(c, 6), 0)
    }

    /** Borderless text button. */
    fun flat(c: Context, s: String): Button = Button(c, null, android.R.attr.borderlessButtonStyle).apply {
        text = s
        isAllCaps = false
        textSize = 16f * scale
        minHeight = sz(c, 48)
        minimumHeight = sz(c, 48)
    }

    /** The monitor draws its aurora behind the bars, while its controls stay in the safe area. */
    @Suppress("DEPRECATION")
    fun edgeToEdge(window: Window) {
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        if (Build.VERSION.SDK_INT >= 28) {
            val attrs = window.attributes
            attrs.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30)
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = attrs
        }
    }

    @Suppress("DEPRECATION")
    fun applyInsets(v: View, pad: Int, edgeToEdgeRoot: View? = null, extraTop: Int = 0) {
        val topPad = pad + extraTop
        v.setPadding(pad, topPad, pad, pad)
        if (edgeToEdgeRoot == null && Build.VERSION.SDK_INT < 35) return
        val host = edgeToEdgeRoot ?: v
        host.setOnApplyWindowInsetsListener { _, w ->
            if (Build.VERSION.SDK_INT >= 30) {
                val safe = w.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(pad + safe.left, topPad + safe.top, pad + safe.right, pad + safe.bottom)
            } else {
                val cutout = if (Build.VERSION.SDK_INT >= 28) w.displayCutout else null
                v.setPadding(
                    pad + maxOf(w.systemWindowInsetLeft, if (Build.VERSION.SDK_INT >= 28) cutout?.safeInsetLeft ?: 0 else 0),
                    topPad + maxOf(w.systemWindowInsetTop, if (Build.VERSION.SDK_INT >= 28) cutout?.safeInsetTop ?: 0 else 0),
                    pad + maxOf(w.systemWindowInsetRight, if (Build.VERSION.SDK_INT >= 28) cutout?.safeInsetRight ?: 0 else 0),
                    pad + maxOf(w.systemWindowInsetBottom, if (Build.VERSION.SDK_INT >= 28) cutout?.safeInsetBottom ?: 0 else 0)
                )
            }
            w
        }
        host.requestApplyInsets()
    }

    fun toast(c: Context, textId: Int) = toast(c, c.getString(textId))

    fun toast(c: Context, s: String) = Toast.makeText(c.applicationContext, s, Toast.LENGTH_LONG).show()

    fun handleBack(activity: Activity, callback: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 33) {
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback
            )
        }
    }

    fun fmtTime(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
    }

    fun fmtSize(c: Context, bytes: Long): String = Formatter.formatShortFileSize(c, bytes)
}
