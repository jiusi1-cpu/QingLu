package com.literec

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Display
import android.view.WindowManager
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Runtime hardware display and video encoder capability probe with pure preset decision logic.
 * Probed once per display geometry and cached in memory without any static device allowlist.
 */
class DeviceRecordingCapabilities(
    val nativeWidth: Int,
    val nativeHeight: Int,
    rawMaxRefreshRate: Float,
    private val encoders: List<EncoderSpec>
) {
    data class EncoderSpec(
        val maxBitrateBps: Int,
        val widthAlignment: Int = 2,
        val heightAlignment: Int = 2,
        val supportsSizeAndRate: (width: Int, height: Int, fps: Int) -> Boolean
    )

    data class PresetSelection(
        val resolution: Int,
        val fps: Int,
        val bitrateMbps: Int
    )

    private enum class ProbeEval { SUPPORTED, UNSUPPORTED, FAILED }

    val shortSide: Int = min(nativeWidth, nativeHeight).coerceAtLeast(0)
    val longSide: Int = max(nativeWidth, nativeHeight).coerceAtLeast(0)
    val maxDisplayRefreshRate: Float =
        if (rawMaxRefreshRate.isFinite() && rawMaxRefreshRate > 0f) rawMaxRefreshRate
        else FALLBACK_REFRESH_RATE_HZ

    val displayRefreshRateRoundedHz: Int =
        maxDisplayRefreshRate.roundToInt().coerceAtLeast(BASELINE_FPS)

    val maxHardwareBitrateBps: Int = encoders
        .maxOfOrNull { it.maxBitrateBps }
        ?.takeIf { it > 0 }
        ?.coerceAtLeast(FALLBACK_MAX_BITRATE_BPS)
        ?: FALLBACK_MAX_BITRATE_BPS

    val maxHardwareBitrateMbps: Int =
        (maxHardwareBitrateBps / 1_000_000).coerceAtLeast(MIN_BITRATE_MBPS)

    fun targetSizeForPreset(resolutionPreset: Int): Pair<Int, Int> {
        if (shortSide <= 0 || longSide <= 0) return BASELINE_RESOLUTION to 1920
        val scale = if (resolutionPreset > 0) min(1.0, resolutionPreset.toDouble() / shortSide) else 1.0
        val targetShort = (shortSide * scale + 1e-6).toInt()
        val targetLong = (longSide * scale + 1e-6).toInt()
        val portrait = nativeWidth <= nativeHeight
        return if (portrait) targetShort to targetLong else targetLong to targetShort
    }

    private fun evaluateEncoders(width: Int, height: Int, fps: Int): ProbeEval {
        if (width <= 0 || height <= 0 || fps <= 0) return ProbeEval.UNSUPPORTED
        if (encoders.isEmpty()) return ProbeEval.FAILED
        var anyEvaluated = false
        for (spec in encoders) {
            val directW = alignDown(width, spec.widthAlignment)
            val directH = alignDown(height, spec.heightAlignment)
            if (directW > 0 && directH > 0) {
                try {
                    val supported = spec.supportsSizeAndRate(directW, directH, fps)
                    anyEvaluated = true
                    if (supported) return ProbeEval.SUPPORTED
                } catch (_: Throwable) {
                }
            }
            val swappedW = alignDown(height, spec.widthAlignment)
            val swappedH = alignDown(width, spec.heightAlignment)
            if (swappedW > 0 && swappedH > 0 && (swappedW != directW || swappedH != directH)) {
                try {
                    val supported = spec.supportsSizeAndRate(swappedW, swappedH, fps)
                    anyEvaluated = true
                    if (supported) return ProbeEval.SUPPORTED
                } catch (_: Throwable) {
                }
            }
        }
        return if (anyEvaluated) ProbeEval.UNSUPPORTED else ProbeEval.FAILED
    }

    fun isSizeAndRateSupported(width: Int, height: Int, fps: Int): Boolean =
        when (evaluateEncoders(width, height, fps)) {
            ProbeEval.SUPPORTED -> true
            ProbeEval.UNSUPPORTED -> false
            ProbeEval.FAILED -> isBaselineFallback(width, height, fps)
        }

    fun isResolutionSupported(resolutionPreset: Int): Boolean = when (resolutionPreset) {
        BASELINE_RESOLUTION -> {
            shortSide <= 0 || shortSide >= MIN_STANDARD_SHORT_SIDE ||
                evaluateEncoders(nativeWidth, nativeHeight, BASELINE_FPS) != ProbeEval.SUPPORTED
        }
        PRESET_2K -> {
            if (shortSide < PRESET_2K) false
            else {
                val (w, h) = targetSizeForPreset(PRESET_2K)
                evaluateEncoders(w, h, BASELINE_FPS) == ProbeEval.SUPPORTED
            }
        }
        PRESET_NATIVE -> {
            shortSide > 0 && longSide > 0 &&
                evaluateEncoders(nativeWidth, nativeHeight, BASELINE_FPS) == ProbeEval.SUPPORTED
        }
        else -> {
            if (resolutionPreset <= 0 || shortSide < resolutionPreset) false
            else {
                val (w, h) = targetSizeForPreset(resolutionPreset)
                isSizeAndRateSupported(w, h, BASELINE_FPS)
            }
        }
    }

    fun enabledResolutions(): List<Int> {
        val enabled = RESOLUTION_PRESETS.filter(::isResolutionSupported)
        return enabled.ifEmpty { listOf(BASELINE_RESOLUTION) }
    }

    fun resolutionOptionStates(): List<Boolean> {
        val enabled = enabledResolutions()
        return RESOLUTION_PRESETS.map { it in enabled }
    }

    fun enabledFrameRates(resolutionPreset: Int): List<Int> {
        val (targetW, targetH) = targetSizeForPreset(resolutionPreset)
        val enabled = FPS_PRESETS.filter { fps ->
            isRefreshRateSupported(fps, maxDisplayRefreshRate) &&
                isSizeAndRateSupported(targetW, targetH, fps)
        }
        return enabled.ifEmpty { listOf(BASELINE_FPS) }
    }

    fun fpsOptionStates(resolutionPreset: Int): List<Boolean> {
        val enabled = enabledFrameRates(resolutionPreset)
        return FPS_PRESETS.map { it in enabled }
    }

    fun enabledBitratesMbps(): List<Int> =
        BITRATE_PRESETS_MBPS.filter { isBitrateSupported(it, maxHardwareBitrateBps) }
            .ifEmpty { listOf(MIN_BITRATE_MBPS) }

    fun bitrateOptionStates(): List<Boolean> {
        val enabled = enabledBitratesMbps()
        return BITRATE_PRESETS_MBPS.map { it in enabled }
    }

    /**
     * Resolves and self-heals a preset triple so no disabled preset can ever remain selected.
     * When switching to a higher resolution lowers the encoder FPS ceiling, FPS smoothly
     * downgrades to the highest available tier at that resolution.
     */
    fun resolvePresetSelection(
        requestedResolution: Int,
        requestedFps: Int,
        requestedBitrateMbps: Int
    ): PresetSelection {
        val validResolutions = enabledResolutions()
        val selectedResolution = if (requestedResolution in validResolutions) {
            requestedResolution
        } else {
            chooseClosestResolution(requestedResolution, validResolutions)
        }

        val validFps = enabledFrameRates(selectedResolution)
        val selectedFps = if (requestedFps in validFps) {
            requestedFps
        } else {
            validFps.lastOrNull { it <= requestedFps } ?: validFps.first()
        }

        val validBitrates = enabledBitratesMbps()
        val selectedBitrate = if (requestedBitrateMbps in validBitrates) {
            requestedBitrateMbps
        } else {
            validBitrates.lastOrNull { it <= requestedBitrateMbps } ?: validBitrates.first()
        }

        return PresetSelection(selectedResolution, selectedFps, selectedBitrate)
    }

    private fun chooseClosestResolution(requested: Int, validResolutions: List<Int>): Int {
        val nativeEffective = shortSide.coerceAtLeast(BASELINE_RESOLUTION)
        fun effectiveShort(preset: Int): Int = when {
            preset == PRESET_NATIVE -> nativeEffective
            preset > 0 -> preset
            else -> BASELINE_RESOLUTION
        }
        val target = effectiveShort(requested)
        val notExceeding = validResolutions.filter { effectiveShort(it) <= target }
        if (notExceeding.isNotEmpty()) {
            val maxShort = notExceeding.maxOf(::effectiveShort)
            val best = notExceeding.filter { effectiveShort(it) == maxShort }
            return if (BASELINE_RESOLUTION in best) BASELINE_RESOLUTION else best.first()
        }
        return validResolutions.minByOrNull(::effectiveShort) ?: BASELINE_RESOLUTION
    }

    companion object {
        const val BASELINE_RESOLUTION = 1080
        const val PRESET_2K = 1440
        const val PRESET_NATIVE = 0
        const val BASELINE_FPS = 60
        const val MIN_BITRATE_MBPS = 15
        const val FALLBACK_MAX_BITRATE_BPS = MIN_BITRATE_MBPS * 1_000_000
        const val FALLBACK_REFRESH_RATE_HZ = 60f
        const val REFRESH_RATE_TOLERANCE_HZ = 1f
        private const val MIN_STANDARD_SHORT_SIDE = 720

        val RESOLUTION_PRESETS = listOf(BASELINE_RESOLUTION, PRESET_2K, PRESET_NATIVE)
        val FPS_PRESETS = listOf(60, 90, 120, 144, 165, 185)
        val BITRATE_PRESETS_MBPS = listOf(15, 25, 40, 60, 80, 100)

        fun alignDown(value: Int, alignment: Int): Int {
            if (value <= 0) return 0
            val step = alignment.coerceAtLeast(1)
            return value / step * step
        }

        fun isRefreshRateSupported(fps: Int, maxDisplayRefreshRate: Float): Boolean {
            val effectiveMax = if (maxDisplayRefreshRate.isFinite() && maxDisplayRefreshRate > 0f) {
                maxDisplayRefreshRate
            } else {
                FALLBACK_REFRESH_RATE_HZ
            }
            return fps <= effectiveMax + REFRESH_RATE_TOLERANCE_HZ
        }

        fun isBitrateSupported(bitrateMbps: Int, maxHardwareBitrateBps: Int): Boolean =
            bitrateMbps == MIN_BITRATE_MBPS ||
                (bitrateMbps > 0 && bitrateMbps * 1_000_000L <= maxHardwareBitrateBps.toLong())

        internal fun isBaselineFallback(width: Int, height: Int, fps: Int): Boolean =
            width > 0 && height > 0 &&
                min(width, height) <= BASELINE_RESOLUTION &&
                fps in 1..BASELINE_FPS

        internal fun isSoftwareCodecName(name: String): Boolean {
            val n = name.trim()
            if (n.isEmpty()) return true
            return n.startsWith("OMX.google.", ignoreCase = true) ||
                n.startsWith("c2.android.", ignoreCase = true) ||
                n.startsWith("c2.google.", ignoreCase = true) ||
                n.startsWith("OMX.ffmpeg.", ignoreCase = true) ||
                n.startsWith("OMX.PV.", ignoreCase = true) ||
                n.contains(".sw.", ignoreCase = true)
        }

        internal fun supportsVideoCapabilities(
            caps: MediaCodecInfo.VideoCapabilities,
            width: Int,
            height: Int,
            fps: Int
        ): Boolean {
            if (width <= 0 || height <= 0 || fps <= 0) return false
            val wa = caps.widthAlignment.coerceAtLeast(1)
            val ha = caps.heightAlignment.coerceAtLeast(1)
            val directW = alignDown(width, wa)
            val directH = alignDown(height, ha)
            if (directW > 0 && directH > 0 &&
                runCatching { caps.areSizeAndRateSupported(directW, directH, fps.toDouble()) }.getOrDefault(false)
            ) {
                return true
            }
            val swappedW = alignDown(height, wa)
            val swappedH = alignDown(width, ha)
            return swappedW > 0 && swappedH > 0 &&
                (swappedW != directW || swappedH != directH) &&
                runCatching { caps.areSizeAndRateSupported(swappedW, swappedH, fps.toDouble()) }.getOrDefault(false)
        }

        private data class CacheEntry(
            val shortSide: Int,
            val longSide: Int,
            val includeHevc: Boolean,
            val maxRefreshRate: Float,
            val encoders: List<EncoderSpec>
        )

        private val probedAvcSpecs: List<EncoderSpec> by lazy {
            probeEncoderSpecs(MediaFormat.MIMETYPE_VIDEO_AVC)
        }

        private val probedHevcSpecs: List<EncoderSpec> by lazy {
            probeEncoderSpecs(MediaFormat.MIMETYPE_VIDEO_HEVC)
        }

        @Volatile
        private var cachedEntry: CacheEntry? = null

        internal fun selectSpecsForCodec(
            preferHevc: Boolean,
            avcSpecs: List<EncoderSpec>,
            hevcSpecs: List<EncoderSpec>
        ): List<EncoderSpec> {
            if (preferHevc && hevcSpecs.isNotEmpty()) return hevcSpecs
            return avcSpecs.ifEmpty { hevcSpecs }
        }

        fun isHardwareHevcSupported(): Boolean =
            runCatching { probedHevcSpecs.isNotEmpty() }.getOrDefault(false)

        fun get(context: Context, includeHevc: Boolean = false): DeviceRecordingCapabilities {
            val screen = runCatching { Caps.screenSize(context) }.getOrNull()
            val width = screen?.x?.takeIf { it > 0 } ?: BASELINE_RESOLUTION
            val height = screen?.y?.takeIf { it > 0 } ?: 1920
            val short = min(width, height)
            val long = max(width, height)
            val effectiveHevc = AndroidCompatPolicy.resolveEffectiveHevc(includeHevc, isHardwareHevcSupported())

            val existing = cachedEntry
            if (existing != null &&
                existing.shortSide == short &&
                existing.longSide == long &&
                existing.includeHevc == effectiveHevc
            ) {
                return DeviceRecordingCapabilities(width, height, existing.maxRefreshRate, existing.encoders)
            }

            val maxRefresh = probeMaxDisplayRefreshRate(context)
            val encoders = selectEncoderSpecs(effectiveHevc)
            cachedEntry = CacheEntry(short, long, effectiveHevc, maxRefresh, encoders)
            return DeviceRecordingCapabilities(width, height, maxRefresh, encoders)
        }

        private fun selectEncoderSpecs(preferHevc: Boolean): List<EncoderSpec> {
            val avc = runCatching { probedAvcSpecs }.getOrDefault(emptyList())
            val hevc = runCatching { probedHevcSpecs }.getOrDefault(emptyList())
            return selectSpecsForCodec(preferHevc, avc, hevc)
        }

        @Suppress("DEPRECATION")
        private fun probeMaxDisplayRefreshRate(context: Context): Float = runCatching {
            val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
                ?: context.getSystemService(WindowManager::class.java)?.defaultDisplay
                ?: return FALLBACK_REFRESH_RATE_HZ
            val maxSupported = display.supportedModes
                ?.asSequence()
                ?.map { it.refreshRate }
                ?.filter { it.isFinite() && it > 0f }
                ?.maxOrNull()
            when {
                maxSupported != null -> maxSupported
                display.refreshRate.isFinite() && display.refreshRate > 0f -> display.refreshRate
                else -> FALLBACK_REFRESH_RATE_HZ
            }
        }.getOrDefault(FALLBACK_REFRESH_RATE_HZ)

        private fun probeEncoderSpecs(mime: String): List<EncoderSpec> = runCatching {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val surfaceSpecs = ArrayList<EncoderSpec>()
            val anySpecs = ArrayList<EncoderSpec>()
            for (info in infos) {
                if (!isHardwareEncoder(info)) continue
                if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
                val codecCaps = try {
                    info.getCapabilitiesForType(mime)
                } catch (_: Throwable) {
                    continue
                }
                val vc = codecCaps.videoCapabilities ?: continue
                val spec = EncoderSpec(
                    maxBitrateBps = runCatching { vc.bitrateRange.upper }.getOrDefault(FALLBACK_MAX_BITRATE_BPS),
                    widthAlignment = runCatching { vc.widthAlignment }.getOrDefault(2).coerceAtLeast(1),
                    heightAlignment = runCatching { vc.heightAlignment }.getOrDefault(2).coerceAtLeast(1),
                    supportsSizeAndRate = { w, h, fps ->
                        vc.areSizeAndRateSupported(w, h, fps.toDouble())
                    }
                )
                anySpecs.add(spec)
                val supportsSurface = runCatching {
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in codecCaps.colorFormats
                }.getOrDefault(false)
                if (supportsSurface) surfaceSpecs.add(spec)
            }
            surfaceSpecs.ifEmpty { anySpecs }
        }.getOrDefault(emptyList())

        private fun isHardwareEncoder(info: MediaCodecInfo): Boolean {
            if (!info.isEncoder) return false
            if (isSoftwareCodecName(info.name)) return false
            return if (Build.VERSION.SDK_INT >= 29) !info.isSoftwareOnly else true
        }
    }
}
