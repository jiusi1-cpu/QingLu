package com.literec

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class AuroraBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private class Light(
        val x: Float, val y: Float, val radius: Float,
        val dx: Float, val dy: Float, val phase: Double, val colors: IntArray
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val matrix = Matrix()
        var radiusPx = 0f
    }

    private val stops = floatArrayOf(0f, 0.43f, 1f)
    private val lights = arrayOf(
        Light(.17f, .09f, .66f, .073f, .077f, 0.0, intArrayOf(0x526E3AFF, 0x206E3AFF, 0x006E3AFF)),
        Light(.83f, .75f, .62f, .062f, .095f, 2.1, intArrayOf(0x3800D2FF, 0x1700D2FF, 0x0000D2FF)),
        Light(.63f, .06f, .48f, .039f, .072f, 4.3, intArrayOf(0x2AFF2E93, 0x0DFF2E93, 0x00FF2E93))
    )
    private var resumed = false
    private var phase = 0f
    private var lastFrame = 0L
    private val drift = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 30_000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = SystemClock.uptimeMillis()
            if (now - lastFrame >= 32L) {
                phase = it.animatedValue as Float
                lastFrame = now
                invalidate()
            }
        }
    }

    fun setMotionActive(active: Boolean) {
        if (resumed == active) return
        resumed = active
        syncDrift()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncDrift()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (isAttachedToWindow) syncDrift()
    }

    override fun onDetachedFromWindow() {
        drift.cancel()
        super.onDetachedFromWindow()
    }

    private fun syncDrift() {
        val show = resumed && isShown && windowVisibility == VISIBLE && GlassMotion.animationsEnabled()
        if (show && !drift.isStarted) {
            drift.start()
            drift.currentPlayTime = (phase * drift.duration).toLong()
        } else if (!show && drift.isStarted) {
            drift.cancel()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        trimGraphics()
    }

    fun trimGraphics() {
        for (light in lights) light.paint.shader = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xFF0A0E1A.toInt())
        if (width == 0 || height == 0) return
        val angle = phase * 2.0 * PI
        for (light in lights) {
            val shader = light.paint.shader ?: RadialGradient(
                0f, 0f, (maxOf(width, height) * light.radius).also { light.radiusPx = it },
                light.colors, stops, Shader.TileMode.CLAMP
            ).also { light.paint.shader = it }
            val x = width * (light.x + light.dx * sin(angle + light.phase).toFloat())
            val y = height * (light.y + light.dy * cos(angle + light.phase).toFloat())
            light.matrix.setTranslate(x, y)
            shader.setLocalMatrix(light.matrix)
            val radius = light.radiusPx
            canvas.drawRect(x - radius, y - radius, x + radius, y + radius, light.paint)
        }
    }
}
