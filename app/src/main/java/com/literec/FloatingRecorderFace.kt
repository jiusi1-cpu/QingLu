package com.literec

import android.content.Context
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Measures the animated face while its WindowManager window remains WRAP_CONTENT. */
class FloatingRecorderFace(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    private lateinit var idle: View
    private lateinit var timer: View
    private lateinit var red: View
    private lateinit var stop: View
    private lateinit var clock: TextView

    private val ball = context.getDrawable(R.drawable.floating_dot_face)
    private val capsule = context.getDrawable(R.drawable.floating_timer_background)
    private var shownClockWidth = 0
    private var pulse = 1f

    var expansion = 0f
        private set
    var stopFraction = 0f
        private set

    override fun onFinishInflate() {
        super.onFinishInflate()
        idle = findViewById(R.id.floating_idle_face)
        timer = findViewById(R.id.floating_timer_face)
        red = findViewById(R.id.floating_recording_indicator)
        stop = findViewById(R.id.floating_stop_indicator)
        clock = findViewById(R.id.floating_clock)
        background = ball
        clipToOutline = true
        clock.typeface = Typeface.MONOSPACE
        clock.fontFeatureSettings = "'tnum' 1"
        clock.setShadowLayer(Ui.dp(context, 1).toFloat(), 0f, 0f, 0xAA000000.toInt())
        showTime(context.getString(R.string.floating_clock_zero))
    }

    fun showTime(value: String) {
        if (clock.text.length != value.length || shownClockWidth == 0) {
            val widest = value.map { if (it in '0'..'9') '8' else it }.joinToString("")
            shownClockWidth = ceil(clock.paint.measureText(widest)).toInt()
            val params = clock.layoutParams
            params.width = shownClockWidth
            clock.layoutParams = params
        }
        if (!clock.text.contentEquals(value)) clock.text = value
    }

    fun expandTo(progress: Float) {
        val fraction = progress.coerceIn(0f, 1f)
        if (expansion == fraction) return
        val wasRound = expansion == 0f
        expansion = fraction
        if (wasRound != (fraction == 0f)) background = if (fraction == 0f) ball else capsule
        idle.alpha = (1f - fraction * 2.2f).coerceIn(0f, 1f)
        timer.alpha = ((fraction - .25f) / .65f).coerceIn(0f, 1f)
        requestLayout()
    }

    fun showStop(progress: Float) {
        stopFraction = progress.coerceIn(0f, 1f)
        stop.alpha = stopFraction
        val scale = .74f + .26f * stopFraction
        stop.scaleX = scale
        stop.scaleY = scale
        red.alpha = (1f - stopFraction) * pulse
    }

    fun setPulse(alpha: Float) {
        pulse = alpha
        red.alpha = (1f - stopFraction) * pulse
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        idle.measure(exact(idle.layoutParams.width), exact(idle.layoutParams.height))
        val timerWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED)
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        else MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.AT_MOST)
        timer.measure(timerWidth, exact(timer.layoutParams.height))
        val width = mix(idle.measuredWidth, timer.measuredWidth)
        val height = mix(idle.measuredHeight, timer.measuredHeight)
        setMeasuredDimension(resolveSize(width, widthMeasureSpec), resolveSize(height, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        center(idle)
        center(timer)
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"

    private fun center(view: View) {
        val x = (width - view.measuredWidth) / 2
        val y = (height - view.measuredHeight) / 2
        view.layout(x, y, x + view.measuredWidth, y + view.measuredHeight)
    }

    private fun exact(size: Int) = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)

    private fun mix(from: Int, to: Int): Int =
        (from + (to - from) * expansion).roundToInt()
}
