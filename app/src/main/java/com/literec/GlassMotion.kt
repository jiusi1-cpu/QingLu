package com.literec

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator

internal object GlassMotion {
    val settle = PathInterpolator(.22f, 1f, .36f, 1f)
    val overshoot = OvershootInterpolator(1.5f)
    const val PRESS_MS = 80L
    const val RELEASE_MS = 230L

    fun animationsEnabled(): Boolean = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()

    fun attach(view: View, canAnimate: () -> Boolean, onPressure: ((Boolean) -> Unit)? = null) {
        view.isHapticFeedbackEnabled = true
        view.setOnTouchListener { touched, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> if (touched.isEnabled) {
                    scale(touched, true, canAnimate())
                    onPressure?.invoke(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    scale(touched, false, canAnimate())
                    onPressure?.invoke(false)
                }
            }
            false
        }
    }

    fun reset(view: View) {
        view.animate().cancel()
        view.isPressed = false
        view.scaleX = 1f
        view.scaleY = 1f
        view.jumpDrawablesToCurrentState()
    }

    private fun scale(view: View, down: Boolean, animate: Boolean) {
        view.animate().cancel()
        val target = if (down) .94f else 1f
        if (animate && animationsEnabled()) {
            view.animate().scaleX(target).scaleY(target)
                .setDuration(if (down) PRESS_MS else RELEASE_MS)
                .setInterpolator(if (down) settle else overshoot)
                .start()
        } else {
            view.scaleX = 1f
            view.scaleY = 1f
        }
    }

    fun tick(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    fun confirm(view: View) {
        val effect = if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM
        else HapticFeedbackConstants.VIRTUAL_KEY
        view.performHapticFeedback(effect)
    }
}

/** A diagonal specular edge, drawn above the XML glass fill. */
internal class GlassRimDrawable(private val corner: Float, stroke: Float) : Drawable() {
    private val rect = RectF()
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
    }

    override fun onBoundsChange(bounds: Rect) {
        rect.set(bounds)
        val inset = rim.strokeWidth / 2f
        rect.inset(inset, inset)
        if (rect.width() > 0f && rect.height() > 0f) {
            rim.shader = LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                intArrayOf(0x59FFFFFF, 0x27A9A3FF, 0x1494C9FF),
                floatArrayOf(0f, .54f, 1f), Shader.TileMode.CLAMP
            )
        }
    }

    override fun draw(canvas: Canvas) {
        if (!rect.isEmpty) canvas.drawRoundRect(rect, corner, corner, rim)
    }

    override fun setAlpha(alpha: Int) { rim.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { rim.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
