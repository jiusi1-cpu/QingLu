package com.literec.compress

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.literec.AuroraBackgroundView
import com.literec.GlassMotion
import com.literec.GlassRimDrawable
import com.literec.PlayerActivity
import com.literec.R
import com.literec.Ui
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class VideoCompressActivity : Activity() {
    private companion object {
        const val RC_PICK_VIDEO = 91
        const val RC_LEGACY_STORAGE = 92
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hevcCap by lazy { VideoCompressProbe.probeHardwareEncoder(VideoCompressPlanner.MIME_HEVC) }
    private val avcCap by lazy { VideoCompressProbe.probeHardwareEncoder(VideoCompressPlanner.MIME_AVC) }

    private lateinit var aurora: AuroraBackgroundView
    private lateinit var pickButton: Button
    private lateinit var fileNameText: TextView
    private lateinit var fileSpecsText: TextView
    private lateinit var warningBanner: TextView
    private lateinit var presetRowViews: List<PresetCardRefs>
    private lateinit var planPreviewText: TextView

    private lateinit var idleActionBox: LinearLayout
    private lateinit var startButton: Button

    private lateinit var progressBox: LinearLayout
    private lateinit var stageText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var cancelButton: Button

    private lateinit var resultBox: LinearLayout
    private lateinit var resultTitleText: TextView
    private lateinit var resultCompareText: TextView
    private lateinit var resultFileText: TextView
    private lateinit var playResultButton: Button
    private lateinit var doneBackButton: Button

    private class PresetCardRefs(
        val preset: CompressPreset,
        val container: LinearLayout,
        val radioDot: TextView,
        val title: TextView,
        val subtitle: TextView
    )

    private var resumed = false
    private var selectedUri: Uri? = null
    private var sourceMeta: SourceVideoMeta? = null
    private var validationResult: CompressValidationResult = CompressValidationResult.INVALID_VIDEO
    private var selectedPreset: CompressPreset = CompressPreset.VISUALLY_LOSSLESS

    private var running = false
    private var activeCancelFlag: AtomicBoolean? = null
    private var activeWorker: Thread? = null
    private var lastResult: CompressExportResult? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.edgeToEdge(window)
        setContentView(buildContentView())
        Ui.handleBack(this, ::handleBackRequest)
        renderState()
    }

    private fun dp(v: Int): Int = Ui.dp(this, v)
    private fun dpF(v: Float): Float = v * resources.displayMetrics.density

    private fun glassCard(): LinearLayout {
        val density = resources.displayMetrics.density
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_glass_panel)
            foreground = GlassRimDrawable(26f * density, density)
            val pad = dp(18)
            setPadding(pad, pad, pad, pad)
        }
    }

    private fun primaryButtonBackground(enabled: Boolean): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            if (enabled) {
                intArrayOf(0xE05680EF.toInt(), 0xCC6556DB.toInt(), 0xB86E3AFF.toInt())
            } else {
                intArrayOf(0x443B4463, 0x382E3550)
            }
        ).apply {
            cornerRadius = dpF(26f)
            setStroke(dp(1).coerceAtLeast(1), if (enabled) 0x80D4E0FF.toInt() else 0x26CAD7FF)
        }

    private fun secondaryButtonBackground(): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xAD141B36.toInt(), 0x8C122540.toInt())
        ).apply {
            cornerRadius = dpF(22f)
            setStroke(dp(1).coerceAtLeast(1), 0x42CAD7FF)
        }

    private fun presetCardBackground(selected: Boolean): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            if (selected) {
                intArrayOf(0x5E5680EF, 0x476556DB, 0x3D6E3AFF)
            } else {
                intArrayOf(0x8A0B0E22.toInt(), 0x660E2036)
            }
        ).apply {
            cornerRadius = dpF(18f)
            setStroke(
                if (selected) (1.3f * resources.displayMetrics.density).roundToInt().coerceAtLeast(1) else dp(1).coerceAtLeast(1),
                if (selected) 0xA8C8D8FF.toInt() else 0x2ECAD7FF
            )
        }

    private fun createProgressDrawable(): LayerDrawable {
        val track = GradientDrawable().apply {
            cornerRadius = dpF(8f)
            setColor(0x36CAD7FF)
        }
        val fill = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(0xFF5680EF.toInt(), 0xFF7B5CFA.toInt(), 0xFF38BDF8.toInt())
        ).apply {
            cornerRadius = dpF(8f)
        }
        val clip = ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL)
        return LayerDrawable(arrayOf(track, clip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
    }

    private fun buildContentView(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(getColor(R.color.monitor_bg))
        }
        aurora = AuroraBackgroundView(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(aurora, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val scroll = ScrollView(this).apply {
            clipToPadding = true
            isFillViewport = true
            isVerticalScrollBarEnabled = false
        }
        Ui.applyInsets(scroll, 0, root, extraTop = dp(8))

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val inset = dp(16)
            setPadding(inset, dp(8), inset, dp(24))
        }

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = Button(this).apply {
            text = getString(R.string.compress_back_chip, getString(R.string.action_back))
            isAllCaps = false
            setTextColor(getColor(R.color.monitor_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = secondaryButtonBackground()
            stateListAnimator = null
            minHeight = dp(38)
            minimumHeight = dp(38)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(14), 0, dp(16), 0)
            setOnClickListener {
                GlassMotion.tick(this)
                handleBackRequest()
            }
        }
        GlassMotion.attach(backBtn, { resumed })
        val pageTitle = TextView(this).apply {
            text = getString(R.string.compress_title)
            setTextColor(getColor(R.color.monitor_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            includeFontPadding = false
            setPadding(dp(14), 0, 0, 0)
        }
        topBar.addView(backBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)))
        topBar.addView(pageTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        page.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        })

        // Card 1: Source Video Selection & Info
        val sourceCard = glassCard()
        fileNameText = TextView(this).apply {
            text = getString(R.string.compress_title)
            setTextColor(getColor(R.color.monitor_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            includeFontPadding = false
        }
        fileSpecsText = TextView(this).apply {
            text = getString(R.string.compress_source_empty)
            setTextColor(getColor(R.color.monitor_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false
            setLineSpacing(dpF(2f), 1f)
        }
        warningBanner = TextView(this).apply {
            visibility = View.GONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        pickButton = Button(this).apply {
            text = getString(R.string.compress_pick_video)
            isAllCaps = false
            setTextColor(getColor(R.color.monitor_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = secondaryButtonBackground()
            stateListAnimator = null
            minHeight = dp(46)
            minimumHeight = dp(46)
            setOnClickListener {
                if (!running) {
                    GlassMotion.confirm(this)
                    openVideoPicker()
                }
            }
        }
        GlassMotion.attach(pickButton, { resumed })

        sourceCard.addView(fileNameText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        sourceCard.addView(fileSpecsText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        sourceCard.addView(warningBanner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        sourceCard.addView(pickButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
            topMargin = dp(14)
        })
        page.addView(sourceCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Card 2: Three Foolproof Presets
        val presetCard = glassCard()
        val presetHeader = TextView(this).apply {
            text = getString(R.string.compress_preset_section)
            setTextColor(getColor(R.color.monitor_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            includeFontPadding = false
        }
        presetCard.addView(presetHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        val presetConfigs = listOf(
            Triple(
                CompressPreset.VISUALLY_LOSSLESS,
                R.string.compress_preset_lossless_title,
                R.string.compress_preset_lossless_desc
            ),
            Triple(
                CompressPreset.PLATFORM_HD,
                R.string.compress_preset_platform_title,
                R.string.compress_preset_platform_desc
            ),
            Triple(
                CompressPreset.FAST_COMPAT_AVC,
                R.string.compress_preset_compat_title,
                R.string.compress_preset_compat_desc
            )
        )
        val builtPresetRows = ArrayList<PresetCardRefs>(3)
        for ((idx, cfg) in presetConfigs.withIndex()) {
            val (preset, titleRes, descRes) = cfg
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (running || selectedPreset == preset) return@setOnClickListener
                    GlassMotion.tick(this)
                    selectedPreset = preset
                    renderState()
                }
            }
            GlassMotion.attach(row, { resumed })

            val dot = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                includeFontPadding = false
                gravity = Gravity.CENTER
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val tView = TextView(this).apply {
                text = getString(titleRes)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                includeFontPadding = false
            }
            val sView = TextView(this).apply {
                text = getString(descRes)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                includeFontPadding = false
                setLineSpacing(dpF(1.5f), 1f)
            }
            textCol.addView(tView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            textCol.addView(sView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            })
            row.addView(dot, LinearLayout.LayoutParams(dp(22), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            presetCard.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx > 0) topMargin = dp(9)
            })
            builtPresetRows.add(PresetCardRefs(preset, row, dot, tView, sView))
        }
        presetRowViews = builtPresetRows

        planPreviewText = TextView(this).apply {
            visibility = View.GONE
            setTextColor(getColor(R.color.monitor_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            alpha = 0.86f
            includeFontPadding = false
        }
        presetCard.addView(planPreviewText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })
        page.addView(presetCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        // Card 3: Action / Progress / Result
        val actionCard = glassCard()

        idleActionBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        startButton = Button(this).apply {
            text = getString(R.string.compress_start)
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            stateListAnimator = null
            minHeight = dp(52)
            minimumHeight = dp(52)
            setOnClickListener {
                if (!running && isEnabled) {
                    GlassMotion.confirm(this)
                    requestStartCompression()
                }
            }
        }
        GlassMotion.attach(startButton, { resumed })
        idleActionBox.addView(startButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)))
        actionCard.addView(idleActionBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        progressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        stageText = TextView(this).apply {
            setTextColor(getColor(R.color.monitor_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressDrawable = createProgressDrawable()
        }
        cancelButton = Button(this).apply {
            text = getString(R.string.monitor_cancel)
            isAllCaps = false
            setTextColor(0xFFFFB4C0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = GradientDrawable().apply {
                cornerRadius = dpF(22f)
                setColor(0x2EFF3B5C)
                setStroke(dp(1).coerceAtLeast(1), 0x59FF6B85)
            }
            stateListAnimator = null
            minHeight = dp(44)
            minimumHeight = dp(44)
            setOnClickListener {
                GlassMotion.tick(this)
                cancelRunningCompression()
            }
        }
        GlassMotion.attach(cancelButton, { resumed })
        progressBox.addView(stageText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        progressBox.addView(progressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)).apply {
            topMargin = dp(12)
        })
        progressBox.addView(cancelButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
            topMargin = dp(14)
        })
        actionCard.addView(progressBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        resultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        resultTitleText = TextView(this).apply {
            setTextColor(0xFF6EE7B7.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            includeFontPadding = false
        }
        resultCompareText = TextView(this).apply {
            setTextColor(getColor(R.color.monitor_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            includeFontPadding = false
        }
        resultFileText = TextView(this).apply {
            setTextColor(getColor(R.color.monitor_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            includeFontPadding = false
        }
        val resultActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        playResultButton = Button(this).apply {
            text = getString(R.string.compress_open_play)
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = primaryButtonBackground(true)
            stateListAnimator = null
            minHeight = dp(46)
            minimumHeight = dp(46)
            setOnClickListener {
                GlassMotion.confirm(this)
                openExportedVideo()
            }
        }
        doneBackButton = Button(this).apply {
            text = getString(R.string.action_back)
            isAllCaps = false
            setTextColor(getColor(R.color.monitor_text))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = secondaryButtonBackground()
            stateListAnimator = null
            minHeight = dp(46)
            minimumHeight = dp(46)
            setOnClickListener {
                GlassMotion.tick(this)
                finish()
            }
        }
        GlassMotion.attach(playResultButton, { resumed })
        GlassMotion.attach(doneBackButton, { resumed })

        resultActions.addView(playResultButton, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
            marginEnd = dp(6)
        })
        resultActions.addView(doneBackButton, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
            marginStart = dp(6)
        })
        resultBox.addView(resultTitleText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        resultBox.addView(resultCompareText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        resultBox.addView(resultFileText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
        })
        resultBox.addView(resultActions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })
        actionCard.addView(resultBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })

        page.addView(actionCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        scroll.addView(page, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return root
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        aurora.setMotionActive(!running)
    }

    override fun onPause() {
        resumed = false
        aurora.setMotionActive(false)
        super.onPause()
    }

    override fun onStop() {
        aurora.setMotionActive(false)
        aurora.trimGraphics()
        super.onStop()
    }

    override fun onDestroy() {
        activeCancelFlag?.set(true)
        activeWorker?.interrupt()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = handleBackRequest()

    private fun handleBackRequest() {
        if (!running) {
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.compress_cancel_confirm_title)
            .setMessage(R.string.compress_cancel_confirm_msg)
            .setPositiveButton(R.string.monitor_cancel) { _, _ ->
                cancelRunningCompression(closeAfter = true)
            }
            .setNegativeButton(R.string.editor_keep_editing, null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun openVideoPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, RC_PICK_VIDEO)
        } catch (_: RuntimeException) {
            val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "video/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { startActivityForResult(fallback, RC_PICK_VIDEO) }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == RC_PICK_VIDEO && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            lastResult = null
            loadSourceVideo(uri)
        }
    }

    private fun loadSourceVideo(uri: Uri) {
        val appCtx = applicationContext
        Thread({
            val meta = VideoCompressProbe.inspectSource(appCtx, uri)
            val freeBytes = VideoCompressProbe.availableStorageBytes(appCtx)
            mainHandler.post {
                if (isDestroyed) return@post
                if (meta == null) {
                    selectedUri = null
                    sourceMeta = null
                    validationResult = CompressValidationResult.INVALID_VIDEO
                    showWarningBanner(getString(R.string.compress_error_invalid), isError = true)
                    Ui.toast(this, R.string.compress_error_invalid)
                    renderState()
                    return@post
                }
                selectedUri = uri
                sourceMeta = meta
                validationResult = VideoCompressPlanner.validateSource(meta, freeBytes)
                if (validationResult == CompressValidationResult.DURATION_OVER_LIMIT) {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.compress_title)
                        .setMessage(R.string.compress_error_over_30_min)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
                renderState()
            }
        }, "ql-compress-inspect").start()
    }

    private fun showWarningBanner(message: String?, isError: Boolean) {
        if (message.isNullOrBlank()) {
            warningBanner.visibility = View.GONE
            return
        }
        warningBanner.visibility = View.VISIBLE
        warningBanner.text = message
        warningBanner.setTextColor(if (isError) 0xFFFF8A98.toInt() else 0xFFFFD88A.toInt())
        warningBanner.background = GradientDrawable().apply {
            cornerRadius = dpF(12f)
            setColor(if (isError) 0x2BFF3B5C else 0x24FFB020)
            setStroke(dp(1).coerceAtLeast(1), if (isError) 0x52FF6B85 else 0x45FFD066)
        }
    }

    private fun renderState() {
        aurora.setMotionActive(resumed && !running)
        pickButton.isEnabled = !running
        pickButton.alpha = if (running) 0.45f else 1f

        val meta = sourceMeta
        if (meta == null) {
            fileNameText.text = getString(R.string.compress_title)
            fileSpecsText.text = getString(R.string.compress_source_empty)
            pickButton.text = getString(R.string.compress_pick_video)
            planPreviewText.visibility = View.GONE
            if (warningBanner.text.isNullOrEmpty()) warningBanner.visibility = View.GONE
        } else {
            pickButton.text = getString(R.string.compress_repick_video)
            fileNameText.text = meta.displayName
            fileSpecsText.text = getString(
                R.string.compress_source_specs,
                Ui.fmtTime(meta.durationMs),
                meta.displayWidth,
                meta.displayHeight,
                meta.frameRate.roundToInt().coerceAtLeast(1),
                Ui.fmtSize(this, meta.sizeBytes)
            )

            val previewPlan = runCatching {
                VideoCompressPlanner.plan(
                    source = meta,
                    preset = selectedPreset,
                    hevcCap = hevcCap,
                    avcCap = avcCap,
                    windows = emptyList(),
                    sdkInt = Build.VERSION.SDK_INT
                )
            }.getOrNull()

            when (validationResult) {
                CompressValidationResult.DURATION_OVER_LIMIT -> {
                    showWarningBanner(getString(R.string.compress_error_over_30_min), isError = true)
                }
                CompressValidationResult.INSUFFICIENT_STORAGE -> {
                    val req = Ui.fmtSize(this, VideoCompressPlanner.requiredFreeStorageBytes(meta.sizeBytes))
                    showWarningBanner(getString(R.string.compress_error_low_storage, req), isError = true)
                }
                CompressValidationResult.INVALID_VIDEO -> {
                    showWarningBanner(getString(R.string.compress_error_invalid), isError = true)
                }
                CompressValidationResult.VALID -> {
                    if (previewPlan?.schedule?.lowSourceBitrateWarning == true) {
                        showWarningBanner(getString(R.string.compress_low_bitrate_hint), isError = false)
                    } else {
                        showWarningBanner(null, isError = false)
                    }
                }
            }

            if (previewPlan != null) {
                val codecLabel = if (previewPlan.selectedMime.equals(VideoCompressPlanner.MIME_HEVC, ignoreCase = true)) {
                    "HEVC (H.265)"
                } else {
                    "H.264 High"
                }
                planPreviewText.visibility = View.VISIBLE
                planPreviewText.text = getString(
                    R.string.compress_plan_preview,
                    previewPlan.displayWidth,
                    previewPlan.displayHeight,
                    previewPlan.targetFps,
                    codecLabel
                )
            } else {
                planPreviewText.visibility = View.GONE
            }
        }

        for (ref in presetRowViews) {
            val selected = ref.preset == selectedPreset
            ref.container.background = presetCardBackground(selected)
            ref.container.isEnabled = !running
            ref.container.alpha = if (running) 0.55f else 1f
            ref.radioDot.text = if (selected) "●" else "○"
            ref.radioDot.setTextColor(if (selected) 0xFF9FB4FF.toInt() else 0xFF6E7894.toInt())
            ref.title.setTextColor(if (selected) 0xFFF5F7FF.toInt() else 0xFFD2DAEE.toInt())
            ref.subtitle.setTextColor(if (selected) 0xFFC5D1F0.toInt() else 0xFF9BA7C7.toInt())
        }

        val canStart = !running && meta != null &&
            validationResult == CompressValidationResult.VALID &&
            (hevcCap != null || avcCap != null)
        idleActionBox.visibility = if (running) View.GONE else View.VISIBLE
        progressBox.visibility = if (running) View.VISIBLE else View.GONE

        startButton.isEnabled = canStart
        startButton.alpha = if (canStart) 1f else 0.48f
        startButton.background = primaryButtonBackground(canStart)

        val res = lastResult
        if (!running && res != null) {
            resultBox.visibility = View.VISIBLE
            resultTitleText.text = getString(R.string.compress_done_badge, getString(R.string.compress_done_title))
            val beforeStr = Ui.fmtSize(this, res.sourceBytes)
            val afterStr = Ui.fmtSize(this, res.outputBytes)
            if (res.comparison.didShrink) {
                resultTitleText.setTextColor(0xFF6EE7B7.toInt())
                resultCompareText.text = getString(
                    R.string.compress_done_saved,
                    beforeStr,
                    afterStr,
                    res.comparison.savedPercent
                )
            } else {
                resultTitleText.setTextColor(0xFFFCD34D.toInt())
                resultCompareText.text = getString(
                    R.string.compress_done_no_shrink,
                    beforeStr,
                    afterStr
                )
            }
            resultFileText.text = res.exportedName
            playResultButton.isEnabled = res.exportedUri != null
            playResultButton.alpha = if (res.exportedUri != null) 1f else 0.45f
        } else {
            resultBox.visibility = View.GONE
        }
    }

    private fun requestStartCompression() {
        val uri = selectedUri ?: return
        val meta = sourceMeta ?: return
        val freeBytes = VideoCompressProbe.availableStorageBytes(this)
        validationResult = VideoCompressPlanner.validateSource(meta, freeBytes)
        if (validationResult != CompressValidationResult.VALID) {
            renderState()
            return
        }
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), RC_LEGACY_STORAGE)
            return
        }
        startCompressionWorker(uri, meta, selectedPreset)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RC_LEGACY_STORAGE) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                requestStartCompression()
            } else {
                Ui.toast(this, R.string.compat_storage_required)
            }
        }
    }

    private fun startCompressionWorker(uri: Uri, meta: SourceVideoMeta, preset: CompressPreset) {
        if (running) return
        val cancelFlag = AtomicBoolean(false)
        activeCancelFlag = cancelFlag
        running = true
        lastResult = null
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        progressBar.progress = 0
        stageText.text = getString(R.string.compress_stage_prescan, 0)
        renderState()

        val appCtx = applicationContext
        val suffix = getString(R.string.compress_export_suffix)
        val cachedHevc = hevcCap
        val cachedAvc = avcCap

        val worker = Thread({
            try {
                val result = VideoCompressTranscoder.execute(
                    context = appCtx,
                    sourceUri = uri,
                    sourceMeta = meta,
                    preset = preset,
                    exportSuffixLabel = suffix,
                    hevcCap = cachedHevc,
                    avcCap = cachedAvc,
                    cancelled = { cancelFlag.get() }
                ) { stage, pct ->
                    mainHandler.post {
                        if (isDestroyed || !running || activeCancelFlag !== cancelFlag) return@post
                        progressBar.progress = pct.coerceIn(0, 100)
                        stageText.text = when (stage) {
                            CompressStage.PRE_SCAN -> getString(R.string.compress_stage_prescan, pct)
                            CompressStage.TRANSCODING -> getString(R.string.compress_stage_transcoding, pct)
                            CompressStage.SAVING_TO_GALLERY -> getString(R.string.compress_stage_saving, pct)
                        }
                    }
                }
                mainHandler.post {
                    if (isDestroyed || activeCancelFlag !== cancelFlag) return@post
                    finishWorkerState()
                    lastResult = result
                    renderState()
                }
            } catch (_: CompressCancelledException) {
                mainHandler.post {
                    if (isDestroyed || activeCancelFlag !== cancelFlag) return@post
                    finishWorkerState()
                    Ui.toast(this, R.string.compress_cancelled)
                    renderState()
                }
            } catch (e: Exception) {
                Log.w("QingLu", "Video compression failed", e)
                mainHandler.post {
                    if (isDestroyed || activeCancelFlag !== cancelFlag) return@post
                    finishWorkerState()
                    if (cancelFlag.get()) {
                        Ui.toast(this, R.string.compress_cancelled)
                    } else {
                        Ui.toast(this, R.string.compress_failed)
                    }
                    renderState()
                }
            }
        }, "ql-video-compress")
        activeWorker = worker
        worker.start()
    }

    private fun cancelRunningCompression(closeAfter: Boolean = false) {
        activeCancelFlag?.set(true)
        activeWorker?.interrupt()
        if (closeAfter) {
            finishWorkerState()
            finish()
        }
    }

    private fun finishWorkerState() {
        running = false
        activeCancelFlag = null
        activeWorker = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun openExportedVideo() {
        val res = lastResult ?: return
        val uri = res.exportedUri ?: return
        try {
            startActivity(PlayerActivity.intent(this, uri, true, res.exportedName))
        } catch (_: RuntimeException) {
            runCatching {
                startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "video/mp4")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                )
            }
        }
    }
}
