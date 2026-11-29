package com.literec

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/** Gives child controls normal taps, and takes ownership once a drag or a hold is recognized. */
class OverlayTouchView(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    var onEngage: (() -> Unit)? = null
    var onDragStart: (() -> Unit)? = null
    var onDrag: ((Float, Float) -> Unit)? = null
    var onRelease: ((Boolean) -> Unit)? = null
    var onHold: (() -> Unit)? = null

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var pointer = -1
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var held = false
    private var suppressTap = false
    private val hold = Runnable {
        if (pointer >= 0 && !dragging) {
            held = true
            GlassMotion.confirm(this)
            onHold?.invoke()
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointer = event.getPointerId(0)
                downX = event.rawX
                downY = event.rawY
                dragging = false
                held = false
                suppressTap = false
                onEngage?.invoke()
                removeCallbacks(hold)
                postDelayed(hold, 1500L)
            }
            MotionEvent.ACTION_MOVE -> {
                if (held || suppressTap) return true
                val index = event.findPointerIndex(pointer)
                if (index >= 0) {
                    val x = if (Build.VERSION.SDK_INT >= 29) event.getRawX(index)
                        else event.rawX - event.x + event.getX(index)
                    val y = if (Build.VERSION.SDK_INT >= 29) event.getRawY(index)
                        else event.rawY - event.y + event.getY(index)
                    val dx = x - downX
                    val dy = y - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        removeCallbacks(hold)
                        cancelChild(event)
                        dragging = true
                        onDragStart?.invoke()
                    }
                    if (dragging) {
                        onDrag?.invoke(dx, dy)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(hold)
                if (!dragging && !held && !suppressTap) cancelChild(event)
                if (!dragging) suppressTap = true
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == pointer) {
                return finishTouch(event, cancel = true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> return finishTouch(event, cancel = false)
        }
        return super.dispatchTouchEvent(event)
    }

    private fun finishTouch(event: MotionEvent, cancel: Boolean): Boolean {
        removeCallbacks(hold)
        val moved = dragging
        val consumed = when {
            moved || suppressTap -> true
            held || cancel -> cancelChild(event)
            else -> super.dispatchTouchEvent(event)
        }
        dragging = false
        pointer = -1
        if (!held) onRelease?.invoke(moved)
        held = false
        suppressTap = false
        return consumed
    }

    private fun cancelChild(event: MotionEvent): Boolean {
        val cancellation = MotionEvent.obtain(event)
        cancellation.action = MotionEvent.ACTION_CANCEL
        val consumed = super.dispatchTouchEvent(cancellation)
        cancellation.recycle()
        return consumed
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER -> onEngage?.invoke()
            MotionEvent.ACTION_HOVER_EXIT -> if (pointer < 0) onRelease?.invoke(false)
        }
        return super.dispatchHoverEvent(event)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(hold)
        pointer = -1
        dragging = false
        held = false
        suppressTap = false
        super.onDetachedFromWindow()
    }
}
