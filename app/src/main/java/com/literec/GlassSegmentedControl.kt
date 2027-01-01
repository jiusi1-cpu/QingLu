package com.literec

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** A Canvas thumb under native, keyboard-focusable radio targets. */
class GlassSegmentedControl @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {
    var onSelectionChanged: ((Int) -> Unit)? = null
    var selectedIndex = -1
        private set

    private val density = resources.displayMetrics.density
    private val inset = (5f * density).toInt()
    private val choices = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val buttons = ArrayList<RadioButton>()
    private val optionEnabled = ArrayList<Boolean>()
    private val frame = RectF()
    private val sheenFrame = RectF()
    private val shaderMatrix = Matrix()
    private val fill = LinearGradient(
        0f, 0f, 1f, 1f,
        intArrayOf(0xB95680EF.toInt(), 0x9A6556DB.toInt(), 0x806E3AFF.toInt()),
        floatArrayOf(0f, .56f, 1f), Shader.TileMode.CLAMP
    )
    private val sheen = LinearGradient(0f, 0f, 0f, 1f, 0x40FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = fill }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = sheen }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x67CCDCFF
        style = Paint.Style.STROKE
        strokeWidth = density
    }
    private var position = -1f
    private var stretch = 0f
    private var pressScale = 1f
    private var shift: ValueAnimator? = null
    private var press: ValueAnimator? = null
    private var motionActive = false

    init {
        setWillNotDraw(false)
        setPadding(inset, inset, inset, inset)
        addView(choices, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    fun setOptions(
        labels: List<CharSequence>,
        monospace: Boolean,
        descriptions: List<CharSequence>? = null
    ) {
        shift?.cancel()
        press?.cancel()
        choices.removeAllViews()
        buttons.clear()
        optionEnabled.clear()
        selectedIndex = -1
        position = -1f
        stretch = 0f
        pressScale = 1f
        val compact = labels.size > 4
        val textSp = if (compact) 13.5f else 15f
        val edgePadding = (if (compact) 2.5f else 4f) * density
        labels.forEachIndexed { index, label ->
            optionEnabled.add(true)
            val button = RadioButton(context).apply {
                text = label
                contentDescription = descriptions?.getOrNull(index) ?: label
                typeface = if (monospace) Typeface.MONOSPACE else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                includeFontPadding = false
                gravity = Gravity.CENTER
                buttonDrawable = null
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(0, 0, 0, 0)
                setBackgroundResource(R.drawable.bg_glass_touch)
                isSingleLine = true
                setHorizontallyScrolling(false)
                setAllCaps(false)
                letterSpacing = 0f
                isSaveEnabled = false
                setOnClickListener {
                    if (!isOptionInteractive(index) || index == selectedIndex) return@setOnClickListener
                    GlassMotion.tick(this)
                    setSelection(index, animate = true)
                    onSelectionChanged?.invoke(index)
                }
            }
            val labelWidth = button.paint.measureText(label.toString())
            button.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
                val available = right - left - 2 * edgePadding
                if (available > 0 && labelWidth > 0) {
                    val scale = minOf(1f, available / labelWidth)
                    if (scale != button.textScaleX) button.textScaleX = scale
                }
            }
            GlassMotion.attach(button, { motionActive }, ::pressThumb)
            buttons.add(button)
            choices.addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        renderLabels()
        invalidate()
    }

    fun setEnabledStates(states: List<Boolean>) {
        require(states.size == buttons.size)
        var changed = false
        for (i in states.indices) {
            if (optionEnabled[i] != states[i]) {
                optionEnabled[i] = states[i]
                changed = true
            }
        }
        if (changed) renderLabels()
    }

    private fun isOptionInteractive(index: Int): Boolean =
        isEnabled && index in optionEnabled.indices && optionEnabled[index]

    fun setSelection(index: Int, animate: Boolean = false) {
        require(index == -1 || index in buttons.indices)
        if (index == selectedIndex && (animate || shift?.isRunning == true || position == index.toFloat())) {
            renderLabels()
            return
        }
        selectedIndex = index
        renderLabels()
        shift?.cancel()
        stretch = 0f
        if (index == -1 || position < 0f || !animate || !motionActive || !GlassMotion.animationsEnabled()) {
            position = index.toFloat()
            invalidate()
            return
        }
        val from = position
        val target = index.toFloat()
        val widthGain = (abs(target - from) * .14f).coerceAtMost(.22f)
        shift = ValueAnimator.ofFloat(from, target).apply {
            duration = 260L
            interpolator = GlassMotion.settle
            addUpdateListener {
                position = it.animatedValue as Float
                // Stretch follows time, while position follows the eased curve.
                stretch = widthGain * sin(it.currentPlayTime.coerceAtMost(duration) / duration.toDouble() * PI).toFloat()
                invalidate()
            }
            start()
        }
    }

    fun setInteractionEnabled(enabled: Boolean) {
        if (isEnabled == enabled) return
        isEnabled = enabled
        renderLabels()
    }

    fun setMotionActive(active: Boolean) {
        if (motionActive == active) return
        motionActive = active
        if (!active) cancelMotion()
    }

    private fun renderLabels() {
        for ((index, child) in buttons.withIndex()) {
            val optEnabled = optionEnabled.getOrElse(index) { true }
            val interactive = isEnabled && optEnabled
            val selected = index == selectedIndex
            child.isChecked = selected
            child.isEnabled = interactive
            child.isClickable = interactive
            child.isFocusable = interactive
            child.alpha = if (optEnabled) 1f else 0.42f
            child.setTextColor(when {
                !optEnabled -> 0xFF6E7894.toInt()
                !isEnabled -> 0xFF8992AF.toInt()
                selected -> 0xFFF5F7FF.toInt()
                else -> 0xFFB5BFD9.toInt()
            })
        }
    }

    private fun pressThumb(down: Boolean) {
        if (!down && pressScale == 1f && press == null) return
        press?.cancel()
        val target = if (down) .94f else 1f
        if (!motionActive) return
        if (!GlassMotion.animationsEnabled()) {
            pressScale = 1f
            invalidate()
            return
        }
        press = ValueAnimator.ofFloat(pressScale, target).apply {
            duration = if (down) GlassMotion.PRESS_MS else GlassMotion.RELEASE_MS
            interpolator = if (down) GlassMotion.settle else GlassMotion.overshoot
            addUpdateListener {
                pressScale = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (position < 0f || buttons.isEmpty() || width <= 2 * inset || height <= 2 * inset) return
        val available = width - 2f * inset
        val cell = available / buttons.size
        val axis = if (layoutDirection == LAYOUT_DIRECTION_RTL) buttons.lastIndex - position else position
        val center = inset + cell * (axis + .5f)
        val gap = 1.5f * density
        val halfWidth = (cell - 2 * gap) * (1f + stretch) * pressScale / 2f
        val halfHeight = (height - 2f * (inset + gap)) * pressScale / 2f
        frame.set(
            maxOf(inset.toFloat(), center - halfWidth), height / 2f - halfHeight,
            minOf(width - inset.toFloat(), center + halfWidth), height / 2f + halfHeight
        )
        val radius = frame.height() / 2f
        shaderMatrix.setScale(frame.width(), frame.height())
        shaderMatrix.postTranslate(frame.left, frame.top)
        fill.setLocalMatrix(shaderMatrix)
        sheen.setLocalMatrix(shaderMatrix)
        fillPaint.alpha = if (isEnabled) 255 else 160
        canvas.drawRoundRect(frame, radius, radius, fillPaint)
        sheenFrame.set(frame)
        sheenFrame.inset(density, density)
        canvas.drawRoundRect(sheenFrame, radius - density, radius - density, sheenPaint)
        canvas.drawRoundRect(frame, radius, radius, rimPaint)
    }

    override fun onDetachedFromWindow() {
        cancelMotion()
        super.onDetachedFromWindow()
    }

    private fun cancelMotion() {
        shift?.cancel()
        press?.cancel()
        shift = null
        press = null
        val dirty = position != selectedIndex.toFloat() || stretch != 0f || pressScale != 1f
        position = selectedIndex.toFloat()
        stretch = 0f
        pressScale = 1f
        for (button in buttons) GlassMotion.reset(button)
        if (dirty) invalidate()
    }
}
