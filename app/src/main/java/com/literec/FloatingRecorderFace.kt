package com.literec

import android.content.Context
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Measures the animated minimalist capsule while its WindowManager window remains WRAP_CONTENT. */
class FloatingRecorderFace(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    private lateinit var idle: View
    private lateinit var timer: View
    private lateinit var statusDot: View
    private lateinit var savingSquare: View
    private lateinit var clock: TextView
    private lateinit var actionsBox: View
    lateinit var pauseResumeButton: ImageView
        private set
    lateinit var stopButton: ImageView
        private set

    private val ball = context.getDrawable(R.drawable.floating_dot_face)
    private val capsule = context.getDrawable(R.drawable.floating_timer_background)
    private val recordingDot = context.getDrawable(R.drawable.floating_dot_recording)
    private val pausedDot = context.getDrawable(R.drawable.floating_dot_paused)
    private var shownClockWidth = 0

    var expansion = 0f
        private set
    var controlsExpanded = false
        private set
    private var pausedState = false
    private var savingVisible = false

    override fun onFinishInflate() {
        super.onFinishInflate()
        idle = findViewById(R.id.floating_idle_face)
        timer = findViewById(R.id.floating_timer_face)
        statusDot = findViewById(R.id.floating_recording_indicator)
        savingSquare = findViewById(R.id.floating_stop_indicator)
        clock = findViewById(R.id.floating_clock)
        actionsBox = findViewById(R.id.floating_actions_box)
        pauseResumeButton = findViewById(R.id.floating_pause_resume_btn)
        stopButton = findViewById(R.id.floating_stop_btn)
        background = ball
        clipToOutline = true
        clock.typeface = Typeface.MONOSPACE
        clock.fontFeatureSettings = "'tnum' 1"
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

    fun setPaused(paused: Boolean) {
        if (pausedState == paused) return
        pausedState = paused
        statusDot.background = if (paused) pausedDot else recordingDot
        pauseResumeButton.setImageResource(
            if (paused) R.drawable.ic_floating_resume else R.drawable.ic_floating_pause
        )
        pauseResumeButton.contentDescription = context.getText(
            if (paused) R.string.action_resume else R.string.action_pause
        )
    }

    fun setControlsExpanded(expanded: Boolean) {
        if (controlsExpanded == expanded) return
        controlsExpanded = expanded
        actionsBox.visibility = if (expanded) View.VISIBLE else View.GONE
        requestLayout()
    }

    fun showSaving(visible: Boolean) {
        if (savingVisible == visible) return
        savingVisible = visible
        savingSquare.alpha = if (visible) 1f else 0f
        statusDot.alpha = if (visible) 0f else 1f
    }

    fun updateLanguage() {
        pauseResumeButton.contentDescription = context.getText(
            if (pausedState) R.string.action_resume else R.string.action_pause
        )
        stopButton.contentDescription = context.getText(R.string.monitor_stop)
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
