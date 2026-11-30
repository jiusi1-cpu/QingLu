package com.literec

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator

class GlassRecordButton @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val metrics = resources.displayMetrics
    private val density = metrics.density
    private val core = RectF()
    private val idlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val reflection = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x24111739 }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, metrics)
        color = 0xFFF7F5FF.toInt()
    }
    private var base = 0f
    private var centerY = 0f
    private var blend = 0f
    private var target = 0f
    private var light = 1f
    private var recordPulse = false
    private var motionActive = false
    private var label: CharSequence = context.getString(R.string.monitor_record)
    private var shape: ValueAnimator? = null
    private val pulse = ValueAnimator.ofFloat(.62f, 1f).apply {
        duration = 1240L
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        interpolator = LinearInterpolator()
        addUpdateListener {
            light = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        isClickable = true
        isFocusable = true
        contentDescription = label
    }

    fun showRecordingState(exposed: Boolean, breathing: Boolean, actionLabel: CharSequence) {
        recordPulse = breathing
        if (label != actionLabel) {
            label = actionLabel
            contentDescription = label
            invalidate()
        }
        val destination = if (exposed) 1f else 0f
        if (destination != target) {
            target = destination
            shape?.cancel()
            if (motionActive && GlassMotion.animationsEnabled() && isShown) {
                shape = ValueAnimator.ofFloat(blend, target).apply {
                    duration = 340L
                    interpolator = GlassMotion.settle
                    addUpdateListener {
                        blend = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                blend = target
                invalidate()
            }
        }
        syncPulse()
    }

    fun setMotionActive(active: Boolean) {
        if (motionActive == active) return
        motionActive = active
        if (!active) cancelShape()
        syncPulse()
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncPulse()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (isAttachedToWindow) {
            if (visibility != VISIBLE) cancelShape()
            syncPulse()
        }
    }

    override fun onDetachedFromWindow() {
        cancelShape()
        pulse.cancel()
        light = 1f
        super.onDetachedFromWindow()
    }

    private fun cancelShape() {
        shape?.cancel()
        shape = null
        if (blend != target) {
            blend = target
            invalidate()
        }
    }

    private fun syncPulse() {
        val visible = motionActive && recordPulse && isShown && windowVisibility == VISIBLE && GlassMotion.animationsEnabled()
        if (visible && !pulse.isStarted) {
            pulse.start()
        } else if (!visible && pulse.isStarted) {
            pulse.cancel()
            light = 1f
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        base = minOf(w * .37f, h * .35f)
        centerY = h * .435f
        trimGraphics()
    }

    fun trimGraphics() {
        idlePaint.shader = null
        activePaint.shader = null
        rim.shader = null
        reflection.shader = null
        glow.shader = null
        invalidate()
    }

    private fun prepareGraphics(x: Float) {
        idlePaint.shader = LinearGradient(x - base, centerY - base, x + base, centerY + base,
            0xFFFF2E63.toInt(), 0xFFFF7B00.toInt(), Shader.TileMode.CLAMP)
        activePaint.shader = LinearGradient(x - base * .42f, centerY - base * .42f, x + base * .42f, centerY + base * .42f,
            0xFFC52551.toInt(), 0xFF83152D.toInt(), Shader.TileMode.CLAMP)
        rim.shader = LinearGradient(x - base, centerY - base, x + base, centerY + base,
            0x73FFFFFF, 0x279186FF, Shader.TileMode.CLAMP)
        reflection.shader = LinearGradient(0f, centerY - base * .68f, 0f, centerY + base * .66f,
            0x48FFF1F1, 0x00FFEBD8, Shader.TileMode.CLAMP)
        glow.shader = RadialGradient(x, centerY, base * 1.32f,
            intArrayOf(0x82FF2E63.toInt(), 0x3EFF4077, 0x0FFF7B00, 0x00FF2E63),
            floatArrayOf(0f, .44f, .78f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (base <= 0f) return
        val x = width / 2f
        if (idlePaint.shader == null) prepareGraphics(x)
        val opacity = if (isEnabled) 1f else .55f
        val pressure = if (isPressed) 1.15f else 1f
        glow.alpha = ((200f + 55f * blend) * light * opacity * pressure).toInt().coerceAtMost(255)
        canvas.drawCircle(x, centerY, base * 1.32f, glow)
        canvas.drawCircle(x, centerY, base, ring)
        canvas.drawCircle(x, centerY, base, rim)

        val half = base * (.67f - .25f * blend)
        val radius = half * (1f - blend) + 8f * density * blend
        core.set(x - half, centerY - half, x + half, centerY + half)
        // Keep the core opaque throughout the cross-fade.
        idlePaint.alpha = (255 * opacity).toInt()
        activePaint.alpha = (255 * blend * opacity).toInt()
        if (blend < 1f) canvas.drawRoundRect(core, radius, radius, idlePaint)
        if (blend > 0f) canvas.drawRoundRect(core, radius, radius, activePaint)
        canvas.drawRoundRect(core, radius, radius, reflection)
        canvas.drawText(label, 0, label.length, x, height - 8f * density, labelPaint)
    }
}
