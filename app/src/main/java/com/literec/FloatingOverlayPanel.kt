package com.literec

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.OvershootInterpolator
import kotlin.math.roundToInt

/** Owns the floating window and its views. The recorder owns time and file finalization. */
internal class FloatingOverlayPanel(
    private val context: Context,
    private val prefs: Prefs,
    private val startRecording: () -> Unit,
    private val togglePauseRecording: () -> Boolean,
    private val stopRecording: () -> Boolean,
    private val hideOverlay: () -> Unit,
    private val onWindowLost: () -> Unit
) {
    private companion object {
        const val IDLE_ALPHA = .85f
        const val IDLE_DIM_ALPHA = .60f
        const val RECORDING_DIM_ALPHA = .48f
        const val ARMED_ALPHA = .95f
        const val IDLE_DIM_MS = 3_000L
        const val RECORDING_DIM_SECONDS = 2L
    }

    private data class DisplayArea(
        val width: Int, val height: Int, val left: Int, val top: Int, val right: Int, val bottom: Int
    )

    private val handler = Handler(Looper.getMainLooper())
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val display = requireNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY))
    private val displayContext = context.createDisplayContext(display)
    @Suppress("DEPRECATION")
    private val windowType = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE
    private val windowContext = if (Build.VERSION.SDK_INT >= 30) displayContext.createWindowContext(windowType, null)
        else displayContext
    private val windows = windowContext.getSystemService(WindowManager::class.java)
    private val res = windowContext.resources
    private val root = LayoutInflater.from(ContextThemeWrapper(windowContext, R.style.MonitorTheme))
        .inflate(R.layout.overlay_dot, null) as OverlayTouchView
    private val face = root.findViewById<FloatingRecorderFace>(R.id.floating_dot_button)
    private val margin = res.getDimensionPixelSize(R.dimen.floating_edge_gap)
    private val initialSize = res.getDimensionPixelSize(R.dimen.floating_dot_size)

    @Suppress("DEPRECATION")
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        windowType,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT
    ).apply {
        title = context.getText(R.string.glass_overlay_notification)
        gravity = Gravity.TOP or Gravity.LEFT
        if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
        if (Build.VERSION.SDK_INT >= 28) {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30)
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private var attached = false
    private var state = RecState.S.IDLE
    private var elapsedText = res.getString(R.string.floating_clock_zero)
    private var lastSeconds = -1L
    private var dimAtSecond = Long.MAX_VALUE
    private var stopRequested = false

    private var area = DisplayArea(0, 0, 0, 0, 0, 0)
    private var rightEdge = false
    private var anchoredRight = false
    private var dragging = false
    private var dragX = 0
    private var dragY = 0
    private var deltaX = 0
    private var deltaY = 0
    private var snap: ValueAnimator? = null
    private var morph: ValueAnimator? = null

    private val active get() = state == RecState.S.RECORDING || state == RecState.S.PAUSED
    private val idleMotion get() = state == RecState.S.IDLE || state == RecState.S.COUNTDOWN
    private val armed get() = stopRequested || face.controlsExpanded
    private val faceWidth get() = if (root.width > 0) root.width else initialSize
    private val faceHeight get() = if (root.height > 0) root.height else initialSize

    private val idleDim = Runnable {
        if (attached && state == RecState.S.IDLE && !dragging) fadeTo(IDLE_DIM_ALPHA)
    }
    private val collapseTimeout = Runnable {
        if (attached && active && !stopRequested) {
            collapseControls()
            syncEnabled()
            if (!dragging) fadeTo(RECORDING_DIM_ALPHA)
        }
    }
    private val tick = object : Runnable {
        override fun run() {
            if (!attached || state != RecState.S.RECORDING) return
            val elapsed = RecState.elapsed().coerceAtLeast(0L)
            updateClock(elapsed)
            if (lastSeconds >= dimAtSecond) {
                dimAtSecond = Long.MAX_VALUE
                if (!armed && !dragging) fadeTo(RECORDING_DIM_ALPHA)
            }
            handler.postDelayed(this, (1_000L - elapsed % 1_000L).coerceAtLeast(16L))
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) {
            if (id == display.displayId && attached) windowLost()
        }
        override fun onDisplayChanged(id: Int) {
            if (id == display.displayId && attached) updateArea(root.rootWindowInsets)
        }
    }

    init {
        GlassMotion.attach(face, { idleMotion })
        face.setOnClickListener { onTap() }
        face.pauseResumeButton.setOnClickListener { onPauseResumeTap() }
        face.stopButton.setOnClickListener { onStopTap() }
        val hideAction = R.id.glass_overlay_accessibility_hide
        face.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.contentDescription = description()
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(hideAction, context.getString(R.string.glass_overlay_hide)))
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                if (action != hideAction) return super.performAccessibilityAction(host, action, args)
                hideOverlay()
                return true
            }
        }
        root.onHold = { if (state == RecState.S.IDLE) hideOverlay() }
        root.onEngage = {
            if (state == RecState.S.IDLE) {
                handler.removeCallbacks(idleDim)
                fadeTo(IDLE_ALPHA)
            }
        }
        root.onDragStart = ::beginDrag
        root.onDrag = { dx, dy ->
            deltaX = dx.roundToInt()
            deltaY = dy.roundToInt()
            place(dragX + deltaX, dragY + deltaY)
        }
        root.onRelease = { moved ->
            if (moved) finishDrag()
            if (state == RecState.S.IDLE) scheduleIdleDim()
        }
        root.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (attached && (r - l != oldR - oldL || b - t != oldB - oldT)) {
                if (dragging) place(screenLeft(), params.y)
                else if (snap?.isRunning != true) dock(params.y)
            }
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            if (attached) updateArea(insets)
            insets
        }
    }

    fun show() {
        refreshArea(null)
        restorePosition()
        root.alpha = IDLE_ALPHA
        windows.addView(root, params)
        attached = true
        displays.registerDisplayListener(displayListener, handler)
        root.requestApplyInsets()
        updateState(RecState.s)
    }

    fun render() {
        if (!attached) return
        if (RecState.s != state) updateState(RecState.s)
        syncEnabled()
    }

    fun updateLanguage() {
        params.title = context.getText(R.string.glass_overlay_notification)
        face.updateLanguage()
        face.contentDescription = description()
    }

    fun dismiss() {
        if (!attached) return
        attached = false
        handler.removeCallbacksAndMessages(null)
        cancelSnap()
        morph?.cancel()
        morph = null
        root.animate().cancel()
        GlassMotion.reset(face)
        runCatching { displays.unregisterDisplayListener(displayListener) }
        try { windows.removeViewImmediate(root) }
        catch (e: RuntimeException) { Log.w("LiteRec", "Floating window removal failed", e) }
    }

    private fun updateState(next: RecState.S) {
        val previous = state
        state = next
        handler.removeCallbacks(tick)
        handler.removeCallbacks(idleDim)
        dimAtSecond = Long.MAX_VALUE
        if (!idleMotion) {
            cancelSnap()
            GlassMotion.reset(face)
        }
        val layer = if (idleMotion) View.LAYER_TYPE_NONE else View.LAYER_TYPE_HARDWARE
        if (face.layerType != layer) face.setLayerType(layer, null)
        val actions = ControlModePolicy.actionsForState(next)
        face.setPaused(actions.indicatorAmber)
        if (next != RecState.S.PAUSED || previous == RecState.S.IDLE) {
            collapseControls()
        }
        if (next != RecState.S.SAVING) {
            stopRequested = false
            face.showSaving(false)
        }
        syncEnabled()

        when (next) {
            RecState.S.IDLE -> {
                morphTo(0f)
                fadeTo(IDLE_ALPHA)
                scheduleIdleDim()
            }
            RecState.S.COUNTDOWN -> {
                morphTo(0f)
                fadeTo(IDLE_ALPHA)
            }
            RecState.S.RECORDING, RecState.S.PAUSED, RecState.S.SAVING -> {
                if (previous == RecState.S.IDLE || previous == RecState.S.COUNTDOWN) lastSeconds = -1L
                morphTo(1f)
                updateClock(RecState.elapsed().coerceAtLeast(0L))
                when (next) {
                    RecState.S.RECORDING -> {
                        if (previous == RecState.S.PAUSED) fadeTo(RECORDING_DIM_ALPHA)
                        else {
                            fadeTo(IDLE_ALPHA)
                            dimAtSecond = lastSeconds + RECORDING_DIM_SECONDS
                        }
                        tick.run()
                    }
                    RecState.S.PAUSED -> {
                        fadeTo(if (face.controlsExpanded) ARMED_ALPHA else RECORDING_DIM_ALPHA)
                    }
                    RecState.S.SAVING -> {
                        collapseControls()
                        face.showSaving(true)
                        fadeTo(IDLE_ALPHA)
                    }
                    else -> Unit
                }
            }
        }
        face.contentDescription = description()
    }

    private fun syncEnabled() {
        val interactive = active && !stopRequested
        face.isEnabled = interactive || (state == RecState.S.IDLE && !RecState.consentInFlight)
        face.pauseResumeButton.isEnabled = interactive
        face.stopButton.isEnabled = interactive
    }

    private fun updateClock(elapsed: Long) {
        val seconds = elapsed / 1_000L
        if (seconds == lastSeconds) return
        lastSeconds = seconds
        elapsedText = Highlights.overlayClock(elapsed)
        face.showTime(elapsedText)
    }

    private fun description(): CharSequence = when {
        state == RecState.S.IDLE -> context.getText(R.string.glass_overlay_start)
        state == RecState.S.COUNTDOWN -> context.getText(R.string.monitor_wait)
        state == RecState.S.SAVING || stopRequested -> context.getText(R.string.monitor_saving)
        armed -> context.getText(R.string.dot_tap_again)
        state == RecState.S.PAUSED -> context.getString(R.string.floating_paused_description, elapsedText)
        else -> context.getString(R.string.floating_recording_description, elapsedText)
    }

    private fun onTap() {
        if (state == RecState.S.IDLE && !RecState.consentInFlight) {
            GlassMotion.confirm(face)
            startRecording()
            return
        }
        if (!active || dragging || stopRequested) return
        dimAtSecond = Long.MAX_VALUE
        GlassMotion.tick(face)
        if (face.controlsExpanded) {
            collapseControls()
            fadeTo(RECORDING_DIM_ALPHA)
        } else {
            face.setControlsExpanded(true)
            fadeTo(ARMED_ALPHA)
            scheduleAutoCollapse()
        }
        syncEnabled()
        face.contentDescription = description()
    }

    private fun onPauseResumeTap() {
        if (!active || dragging || stopRequested) return
        val wasPaused = state == RecState.S.PAUSED
        GlassMotion.tick(face.pauseResumeButton)
        if (togglePauseRecording()) {
            if (wasPaused) {
                collapseControls()
                fadeTo(RECORDING_DIM_ALPHA)
            } else {
                scheduleAutoCollapse()
            }
        }
    }

    private fun onStopTap() {
        if (!active || dragging || stopRequested) return
        GlassMotion.confirm(face.stopButton)
        handler.removeCallbacks(collapseTimeout)
        stopRequested = stopRecording()
        if (stopRequested) {
            face.setControlsExpanded(false)
            face.showSaving(true)
        } else {
            collapseControls()
            fadeTo(RECORDING_DIM_ALPHA)
        }
        syncEnabled()
        face.contentDescription = description()
    }

    private fun scheduleAutoCollapse() {
        handler.removeCallbacks(collapseTimeout)
        handler.postDelayed(collapseTimeout, ControlModePolicy.CAPSULE_AUTO_COLLAPSE_MS)
    }

    private fun collapseControls() {
        handler.removeCallbacks(collapseTimeout)
        face.setControlsExpanded(false)
        face.contentDescription = description()
    }

    private fun morphTo(target: Float) {
        morph?.cancel()
        morph = null
        if (!idleMotion || face.expansion == target || !GlassMotion.animationsEnabled()) {
            face.expandTo(target)
            return
        }
        morph = ValueAnimator.ofFloat(face.expansion, target).apply {
            duration = 260L
            interpolator = GlassMotion.settle
            addUpdateListener { face.expandTo(it.animatedValue as Float) }
            start()
        }
    }

    private fun fadeTo(alpha: Float) {
        root.animate().cancel()
        if (root.alpha == alpha) return
        if (idleMotion && GlassMotion.animationsEnabled()) {
            root.animate().alpha(alpha).setDuration(210L).setInterpolator(GlassMotion.settle).start()
        } else root.alpha = alpha
    }

    private fun scheduleIdleDim() {
        handler.removeCallbacks(idleDim)
        handler.postDelayed(idleDim, IDLE_DIM_MS)
    }

    private fun beginDrag() {
        dragging = true
        cancelSnap()
        handler.removeCallbacks(idleDim)
        dimAtSecond = Long.MAX_VALUE
        if (!stopRequested) collapseControls()
        dragX = screenLeft()
        dragY = params.y
        deltaX = 0
        deltaY = 0
        place(dragX, dragY)
        fadeTo(IDLE_ALPHA)
    }

    private fun finishDrag() {
        dragging = false
        val left = screenLeft().coerceIn(minX(), maxX())
        rightEdge = left - minX() > maxX() - left
        val y = params.y.coerceIn(minY(), maxY())
        val span = maxY() - minY()
        val permille = if (span == 0) 0 else ((y - minY()) * 1000f / span).roundToInt()
        prefs.rememberOverlayDock(Prefs.OverlayDock(edgeX(), y, area.width, area.height, rightEdge, permille))
        if (active) fadeTo(if (armed) ARMED_ALPHA else RECORDING_DIM_ALPHA)
        if (!idleMotion || !GlassMotion.animationsEnabled() || left == edgeX()) {
            dock(y)
            return
        }
        val motion = ValueAnimator.ofFloat(0f, 1f)
        snap = motion
        motion.duration = 250L
        motion.interpolator = OvershootInterpolator(.8f)
        motion.addUpdateListener {
            val offset = ((edgeX() - left) * (it.animatedValue as Float)).roundToInt()
            place(left + offset, y)
        }
        motion.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (snap !== motion) return
                snap = null
                if (attached && !dragging) dock(y)
            }
        })
        motion.start()
    }

    private fun cancelSnap() {
        val previous = snap
        snap = null
        previous?.cancel()
    }

    private fun maxPhysicalX() = (area.width - faceWidth).coerceAtLeast(0)
    private fun minX() = (area.left + margin).coerceIn(0, maxPhysicalX())
    private fun maxX() = (maxPhysicalX() - area.right - margin).coerceIn(minX(), maxPhysicalX())
    private fun maxPhysicalY() = (area.height - faceHeight).coerceAtLeast(0)
    private fun minY() = (area.top + margin).coerceIn(0, maxPhysicalY())
    private fun maxY() = (maxPhysicalY() - area.bottom - margin).coerceIn(minY(), maxPhysicalY())
    private fun edgeX() = if (rightEdge) maxX() else minX()
    private fun screenLeft() = if (anchoredRight) area.width - faceWidth - params.x else params.x

    private fun dock(y: Int) = place(edgeX(), y, anchorRight = rightEdge)

    private fun restorePosition() {
        val saved = prefs.overlayDock()
        rightEdge = saved.right
        val sameDisplay = saved.width == area.width && saved.height == area.height
        val y = if (sameDisplay && saved.y >= 0) saved.y
        else minY() + (maxY() - minY()) * saved.yPermille.coerceIn(0, 1000) / 1000
        dock(y)
    }

    @Suppress("DEPRECATION")
    private fun place(left: Int, top: Int, anchorRight: Boolean = false) {
        val clampedLeft = left.coerceIn(minX(), maxX())
        val x = if (anchorRight) maxPhysicalX() - clampedLeft else clampedLeft
        val y = top.coerceIn(minY(), maxY())
        val gravity = Gravity.TOP or if (anchorRight) Gravity.RIGHT else Gravity.LEFT
        if (params.x == x && params.y == y && params.gravity == gravity) return
        params.x = x
        params.y = y
        params.gravity = gravity
        anchoredRight = anchorRight
        if (!attached) return
        try { windows.updateViewLayout(root, params) }
        catch (_: WindowManager.BadTokenException) { windowLost() }
        catch (_: IllegalArgumentException) { windowLost() }
        catch (_: SecurityException) { windowLost() }
    }

    private fun windowLost() {
        dismiss()
        onWindowLost()
    }

    private fun updateArea(insets: WindowInsets?) {
        val x = screenLeft()
        val y = params.y
        val changed = try { refreshArea(insets) } catch (e: RuntimeException) {
            Log.w("LiteRec", "Floating window bounds unavailable", e)
            windowLost()
            return
        }
        if (!changed) return
        cancelSnap()
        if (active && armed && !stopRequested) {
            collapseControls()
            fadeTo(RECORDING_DIM_ALPHA)
        }
        if (dragging) {
            val clampedX = x.coerceIn(minX(), maxX())
            val clampedY = y.coerceIn(minY(), maxY())
            dragX = clampedX - deltaX
            dragY = clampedY - deltaY
            place(clampedX, clampedY)
        } else restorePosition()
    }

    @Suppress("DEPRECATION")
    private fun refreshArea(insets: WindowInsets?): Boolean {
        val old = area
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = windows.maximumWindowMetrics
            val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val gestures = metrics.windowInsets.getInsets(WindowInsets.Type.systemGestures())
            area = DisplayArea(
                metrics.bounds.width(), metrics.bounds.height(),
                maxOf(bars.left, gestures.left), bars.top, maxOf(bars.right, gestures.right),
                maxOf(bars.bottom, gestures.bottom)
            )
        } else {
            val displaySize = Point().also(display::getRealSize)
            val sameDisplay = old.width == displaySize.x && old.height == displaySize.y
            var left = insets?.stableInsetLeft ?: 0
            var top = insets?.stableInsetTop ?: 0
            var right = insets?.stableInsetRight ?: 0
            var bottom = insets?.stableInsetBottom ?: 0
            if (Build.VERSION.SDK_INT >= 28) insets?.displayCutout?.let {
                left = maxOf(left, it.safeInsetLeft)
                top = maxOf(top, it.safeInsetTop)
                right = maxOf(right, it.safeInsetRight)
                bottom = maxOf(bottom, it.safeInsetBottom)
            }
            if (Build.VERSION.SDK_INT >= 29 && insets != null) {
                val gestures = insets.systemGestureInsets
                left = maxOf(left, gestures.left)
                right = maxOf(right, gestures.right)
                bottom = maxOf(bottom, gestures.bottom)
            }
            // On older OS releases, the window may stop receiving an inset after moving away from it.
            if (sameDisplay) {
                left = maxOf(left, old.left)
                top = maxOf(top, old.top)
                right = maxOf(right, old.right)
                bottom = maxOf(bottom, old.bottom)
            }
            area = DisplayArea(displaySize.x, displaySize.y, left, top, right, bottom)
        }
        return area != old
    }
}
