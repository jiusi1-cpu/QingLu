package com.literec.compress

import android.media.MediaCodecInfo
import android.media.MediaFormat
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class CompressPreset(val id: Int) {
    /** Tier 1 (Default): Original resolution & FPS, HW HEVC (fallback H.264 High), VBR + B-frames + 4s GOP + Per-Scene VBR. */
    VISUALLY_LOSSLESS(0),

    /** Tier 2: Max 1080p + 60 FPS (never upscale or interpolate), HW HEVC (fallback H.264 High), VBR + B-frames + Per-Scene VBR. */
    PLATFORM_HD(1),

    /** Tier 3: Original resolution & FPS, HW H.264 High + B-frames + 4s GOP + Per-Scene VBR. */
    FAST_COMPAT_AVC(2);

    companion object {
        fun fromId(id: Int): CompressPreset = entries.firstOrNull { it.id == id } ?: VISUALLY_LOSSLESS
    }
}

data class SourceVideoMeta(
    val displayName: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val encodedWidth: Int,
    val encodedHeight: Int,
    val rotationDegrees: Int,
    val frameRate: Float,
    val videoMime: String,
    val audioMime: String?,
    val estimatedVideoBitrateBps: Long
) {
    val displayWidth: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) encodedHeight else encodedWidth

    val displayHeight: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) encodedWidth else encodedHeight
}

data class EncoderCapSpec(
    val mime: String,
    val codecName: String,
    val maxWidth: Int,
    val maxHeight: Int,
    val widthAlignment: Int = 2,
    val heightAlignment: Int = 2,
    val minBitrateBps: Int = 300_000,
    val maxBitrateBps: Int = 100_000_000,
    val supportsVbr: Boolean = true,
    val supportedProfiles: Set<Int> = emptySet(),
    val maxSupportedFps: Int = 240,
    val sizeAndRateChecker: ((Int, Int, Int) -> Boolean)? = null
) {
    fun supportsSize(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val direct = width <= maxWidth && height <= maxHeight
        val swapped = height <= maxWidth && width <= maxHeight
        return direct || swapped
    }

    fun supportsSizeAndFps(width: Int, height: Int, fps: Int): Boolean {
        if (!supportsSize(width, height)) return false
        if (fps > maxSupportedFps) return false
        return sizeAndRateChecker?.invoke(width, height, fps) ?: true
    }
}

data class SampleWindow(
    val windowIndex: Int,
    val startUs: Long,
    val endUs: Long,
    val frameCount: Int,
    val totalBytes: Long
) {
    val durationUs: Long get() = max(1L, endUs - startUs)
    val avgFrameBytes: Double get() = if (frameCount > 0) totalBytes.toDouble() / frameCount else 0.0
    val bitrateBps: Long get() = (totalBytes * 8_000_000L) / durationUs
}

data class SceneBitrateWindow(
    val windowIndex: Int,
    val startUs: Long,
    val endUs: Long,
    val complexityMultiplier: Float,
    val targetBitrateBps: Int
)

data class SceneBitrateSchedule(
    val baseTargetBitrateBps: Int,
    val averageTargetBitrateBps: Int,
    val sourceVideoBitrateBps: Long,
    val lowSourceBitrateWarning: Boolean,
    val windows: List<SceneBitrateWindow>
) {
    fun targetBitrateAt(ptsUs: Long): Int {
        if (windows.isEmpty()) return baseTargetBitrateBps
        val idx = (ptsUs.coerceAtLeast(0L) / VideoCompressPlanner.SCENE_WINDOW_US).toInt()
        return windows[idx.coerceIn(0, windows.lastIndex)].targetBitrateBps
    }
}

data class EncoderAttemptSpec(
    val mime: String,
    val codecName: String?,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val iFrameIntervalSec: Int,
    val useVbr: Boolean,
    val profile: Int?,
    val maxBFrames: Int
)

data class VideoCompressPlan(
    val preset: CompressPreset,
    val selectedMime: String,
    val fellBackToAvc: Boolean,
    val targetEncodedWidth: Int,
    val targetEncodedHeight: Int,
    val rotationDegrees: Int,
    val targetFps: Int,
    val shouldDecimateFps: Boolean,
    val schedule: SceneBitrateSchedule,
    val encoderAttempts: List<EncoderAttemptSpec>
) {
    val displayWidth: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) targetEncodedHeight else targetEncodedWidth

    val displayHeight: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) targetEncodedWidth else targetEncodedHeight
}

enum class CompressValidationResult {
    VALID,
    INVALID_VIDEO,
    DURATION_OVER_LIMIT,
    INSUFFICIENT_STORAGE
}

data class SizeComparisonSummary(
    val sourceBytes: Long,
    val outputBytes: Long,
    val didShrink: Boolean,
    val savedBytes: Long,
    val savedPercent: Int
)

object VideoCompressPlanner {
    const val MIME_HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC
    const val MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC

    /** Strict 30-minute cap: 1,800,000 ms allowed; 1,800,001 ms rejected. */
    const val MAX_DURATION_MS = 30L * 60L * 1_000L
    const val MIN_FREE_STORAGE_BYTES = 500L * 1024L * 1024L
    const val STORAGE_MULTIPLIER = 1.2
    const val SCENE_WINDOW_US = 2_000_000L
    const val DEFAULT_GOP_SECONDS = 4

    const val MIN_SCENE_MULTIPLIER = 0.55f
    const val MAX_SCENE_MULTIPLIER = 1.45f

    const val PLATFORM_HD_MAX_SHORT_SIDE = 1080
    const val PLATFORM_HD_MAX_FPS = 60

    fun requiredFreeStorageBytes(sourceSizeBytes: Long): Long {
        val scaled = if (sourceSizeBytes > 0L) ceil(sourceSizeBytes * STORAGE_MULTIPLIER).toLong() else 0L
        return max(MIN_FREE_STORAGE_BYTES, scaled)
    }

    fun validateSource(
        meta: SourceVideoMeta,
        availableStorageBytes: Long
    ): CompressValidationResult {
        if (meta.encodedWidth <= 0 || meta.encodedHeight <= 0 || meta.durationMs <= 0L) {
            return CompressValidationResult.INVALID_VIDEO
        }
        if (meta.durationMs > MAX_DURATION_MS) {
            return CompressValidationResult.DURATION_OVER_LIMIT
        }
        if (availableStorageBytes < requiredFreeStorageBytes(meta.sizeBytes)) {
            return CompressValidationResult.INSUFFICIENT_STORAGE
        }
        return CompressValidationResult.VALID
    }

    fun isDurationAllowed(durationMs: Long): Boolean =
        durationMs in 1L..MAX_DURATION_MS

    fun isStorageSufficient(availableBytes: Long, sourceSizeBytes: Long): Boolean =
        availableBytes >= requiredFreeStorageBytes(sourceSizeBytes)

    private fun gcd(a: Int, b: Int): Int {
        var x = a.coerceAtLeast(1)
        var y = b.coerceAtLeast(1)
        while (y != 0) {
            val t = x % y
            x = y
            y = t
        }
        return x
    }

    fun effectiveAlignment(codecAlignment: Int): Int {
        val base = 2
        val reported = max(2, codecAlignment)
        return (base / gcd(base, reported)) * reported
    }

    /**
     * Computes aligned target encoded dimensions without ever upscaling beyond source dimensions.
     */
    fun computeTargetDimensions(
        sourceWidth: Int,
        sourceHeight: Int,
        maxShortSideCap: Int,
        encoderCap: EncoderCapSpec
    ): Pair<Int, Int> {
        val srcW = max(2, sourceWidth)
        val srcH = max(2, sourceHeight)
        val srcShort = min(srcW, srcH)
        val srcLong = max(srcW, srcH)

        var scale = 1.0
        if (maxShortSideCap > 0 && srcShort > maxShortSideCap) {
            scale = min(scale, maxShortSideCap.toDouble() / srcShort.toDouble())
        }

        val encMaxShort = min(encoderCap.maxWidth, encoderCap.maxHeight).coerceAtLeast(2)
        val encMaxLong = max(encoderCap.maxWidth, encoderCap.maxHeight).coerceAtLeast(2)
        if (srcShort * scale > encMaxShort) {
            scale = min(scale, encMaxShort.toDouble() / srcShort.toDouble())
        }
        if (srcLong * scale > encMaxLong) {
            scale = min(scale, encMaxLong.toDouble() / srcLong.toDouble())
        }
        scale = scale.coerceIn(0.05, 1.0)

        val alignW = effectiveAlignment(encoderCap.widthAlignment)
        val alignH = effectiveAlignment(encoderCap.heightAlignment)

        val scaledW = max(alignW, ((srcW * scale + 1e-6).toInt() / alignW) * alignW).coerceAtMost((srcW / alignW).coerceAtLeast(1) * alignW)
        val scaledH = max(alignH, ((srcH * scale + 1e-6).toInt() / alignH) * alignH).coerceAtMost((srcH / alignH).coerceAtLeast(1) * alignH)
        return scaledW to scaledH
    }

    /**
     * Computes target FPS without ever interpolating/increasing above the source frame rate.
     */
    fun computeTargetFps(
        sourceFps: Float,
        preset: CompressPreset,
        targetWidth: Int,
        targetHeight: Int,
        encoderCap: EncoderCapSpec
    ): Int {
        val cleanSourceFps = if (sourceFps.isFinite() && sourceFps >= 1f) sourceFps else 30f
        val roundedSourceFps = cleanSourceFps.roundToInt().coerceIn(1, 240)
        val presetCap = if (preset == CompressPreset.PLATFORM_HD) PLATFORM_HD_MAX_FPS else roundedSourceFps
        var candidate = min(roundedSourceFps, presetCap).coerceAtMost(encoderCap.maxSupportedFps.coerceAtLeast(1))

        if (!encoderCap.supportsSizeAndFps(targetWidth, targetHeight, candidate)) {
            val fallbacks = listOf(165, 144, 120, 90, 60, 48, 30, 24).filter { it < candidate }
            candidate = fallbacks.firstOrNull { encoderCap.supportsSizeAndFps(targetWidth, targetHeight, it) }
                ?: min(30, candidate)
        }
        return candidate.coerceAtLeast(1)
    }

    /**
     * Accumulates raw video sample sizes in O(windows) memory without decoding any frame.
     */
    class WindowAccumulator(private val windowDurationUs: Long = SCENE_WINDOW_US) {
        private class Bucket(
            val index: Int,
            var minPtsUs: Long = Long.MAX_VALUE,
            var maxPtsUs: Long = 0L,
            var frames: Int = 0,
            var bytes: Long = 0L
        )

        private val buckets = ArrayList<Bucket>()
        var totalBytes: Long = 0L
            private set
        var totalFrames: Int = 0
            private set
        var firstPtsUs: Long = Long.MAX_VALUE
            private set
        var lastPtsUs: Long = 0L
            private set

        fun addSample(ptsUs: Long, sizeBytes: Int) {
            if (sizeBytes <= 0) return
            val safePts = ptsUs.coerceAtLeast(0L)
            if (firstPtsUs == Long.MAX_VALUE) firstPtsUs = safePts
            val relPts = (safePts - firstPtsUs).coerceAtLeast(0L)
            if (safePts > lastPtsUs) lastPtsUs = safePts

            val idx = (relPts / windowDurationUs).toInt().coerceAtLeast(0)
            while (buckets.size <= idx) {
                buckets.add(Bucket(buckets.size))
            }
            val b = buckets[idx]
            b.minPtsUs = min(b.minPtsUs, relPts)
            b.maxPtsUs = max(b.maxPtsUs, relPts)
            b.frames += 1
            b.bytes += sizeBytes.toLong()
            totalBytes += sizeBytes.toLong()
            totalFrames += 1
        }

        fun build(totalDurationUs: Long = 0L): List<SampleWindow> {
            if (buckets.isEmpty()) return emptyList()
            val maxSpanUs = max(totalDurationUs, if (firstPtsUs != Long.MAX_VALUE) lastPtsUs - firstPtsUs else 0L)
            return buckets.map { b ->
                val winStart = b.index * windowDurationUs
                val naturalEnd = (b.index + 1) * windowDurationUs
                val winEnd = if (b.index == buckets.lastIndex && maxSpanUs > winStart) {
                    max(winStart + 250_000L, min(naturalEnd, maxSpanUs))
                } else {
                    naturalEnd
                }
                SampleWindow(
                    windowIndex = b.index,
                    startUs = winStart,
                    endUs = max(winStart + 1L, winEnd),
                    frameCount = b.frames,
                    totalBytes = b.bytes
                )
            }
        }
    }

    /**
     * Estimates source FPS from the first sample timestamps when MediaFormat omits KEY_FRAME_RATE.
     */
    fun estimateFpsFromSampleTimes(ptsUs: List<Long>, fallbackFps: Float = 30f): Float {
        if (ptsUs.size < 4) return if (fallbackFps > 1f) fallbackFps else 30f
        val sorted = ptsUs.sorted()
        val deltas = ArrayList<Long>(sorted.size - 1)
        for (i in 1 until sorted.size) {
            val d = sorted[i] - sorted[i - 1]
            if (d in 2_000L..200_000L) deltas.add(d)
        }
        if (deltas.isEmpty()) return if (fallbackFps > 1f) fallbackFps else 30f
        deltas.sort()
        val medianDeltaUs = deltas[deltas.size / 2]
        val rawFps = (1_000_000f / medianDeltaUs.toFloat()).coerceIn(1f, 240f)
        val standardRates = intArrayOf(24, 25, 30, 48, 50, 60, 90, 120, 144, 165, 185, 240)
        val snapped = standardRates.firstOrNull { kotlin.math.abs(it - rawFps) <= 1.6f }
        return snapped?.toFloat() ?: rawFps
    }

    /**
     * Builds the Per-Scene dynamic VBR schedule from zero-decode sample windows.
     */
    fun buildSceneBitrateSchedule(
        preset: CompressPreset,
        mime: String,
        targetWidth: Int,
        targetHeight: Int,
        targetFps: Int,
        sourceVideoBitrateBps: Long,
        encoderCap: EncoderCapSpec,
        windows: List<SampleWindow>
    ): SceneBitrateSchedule {
        val isHevc = mime.equals(MIME_HEVC, ignoreCase = true)
        val pixels = targetWidth.toLong() * targetHeight.toLong()
        // Temporal redundancy grows above 60 FPS, so effective bitrate scales sublinearly at 90-185 FPS.
        val effectiveFps = if (targetFps <= 60) {
            targetFps.toDouble()
        } else {
            60.0 + (targetFps - 60) * 0.55
        }

        val perceptualBpp = when (preset) {
            CompressPreset.VISUALLY_LOSSLESS -> if (isHevc) 0.088 else 0.125
            CompressPreset.PLATFORM_HD -> if (isHevc) 0.062 else 0.088
            CompressPreset.FAST_COMPAT_AVC -> 0.115
        }
        val perceptualTargetBps = (pixels * effectiveFps * perceptualBpp).toLong()

        val desiredRatioOfSource = when (preset) {
            CompressPreset.VISUALLY_LOSSLESS -> if (isHevc) 0.44 else 0.58
            CompressPreset.PLATFORM_HD -> if (isHevc) 0.28 else 0.38
            CompressPreset.FAST_COMPAT_AVC -> 0.60
        }
        val hardMaxRatioOfSource = when (preset) {
            CompressPreset.VISUALLY_LOSSLESS -> 0.80
            CompressPreset.PLATFORM_HD -> 0.68
            CompressPreset.FAST_COMPAT_AVC -> 0.85
        }

        val minQualityFloorBps = max(
            encoderCap.minBitrateBps.toLong(),
            (pixels * min(targetFps, 30) * (if (isHevc) 0.014 else 0.020)).toLong().coerceAtLeast(350_000L)
        )
        val hwMaxBps = encoderCap.maxBitrateBps.toLong().coerceAtLeast(minQualityFloorBps)

        val validSourceBps = sourceVideoBitrateBps.coerceAtLeast(400_000L)
        val hardCeilingBps = (validSourceBps * hardMaxRatioOfSource).toLong()
        val lowSourceBitrateWarning = hardCeilingBps <= minQualityFloorBps

        val rawBaseBps = if (sourceVideoBitrateBps > 0L) {
            val ratioTarget = (validSourceBps * desiredRatioOfSource).toLong()
            // Take the conservative side of perceptual ceiling and source-ratio target, while keeping decent floor when source has headroom.
            val floorWithHeadroom = min(perceptualTargetBps, (validSourceBps * 0.35).toLong())
            min(perceptualTargetBps, max(ratioTarget, floorWithHeadroom)).coerceAtMost(hardCeilingBps)
        } else {
            perceptualTargetBps
        }

        val absoluteCeilingBps = if (sourceVideoBitrateBps > 0L) {
            min(hwMaxBps, max(encoderCap.minBitrateBps.toLong(), (validSourceBps * 0.88).toLong()))
        } else {
            hwMaxBps
        }

        val effectiveFloorBps = min(minQualityFloorBps, absoluteCeilingBps)
        val baseTargetBps = rawBaseBps.coerceIn(effectiveFloorBps, absoluteCeilingBps).toInt()

        if (windows.isEmpty()) {
            return SceneBitrateSchedule(
                baseTargetBitrateBps = baseTargetBps,
                averageTargetBitrateBps = baseTargetBps,
                sourceVideoBitrateBps = sourceVideoBitrateBps,
                lowSourceBitrateWarning = lowSourceBitrateWarning,
                windows = emptyList()
            )
        }

        val activeWindows = windows.filter { it.totalBytes > 0L && it.frameCount > 0 }
        val totalWindowDurationUs = activeWindows.sumOf { it.durationUs }.coerceAtLeast(1L)
        val meanSourceWinBps = if (activeWindows.isNotEmpty()) {
            (activeWindows.sumOf { it.totalBytes } * 8_000_000.0) / totalWindowDurationUs.toDouble()
        } else {
            validSourceBps.toDouble()
        }.coerceAtLeast(1.0)

        // Compute raw per-window multipliers from relative frame/window complexity in [0.55x, 1.45x].
        val rawMultipliers = windows.map { w ->
            if (w.totalBytes <= 0L || w.frameCount <= 0) {
                1.0f
            } else {
                val rel = (w.bitrateBps.toDouble() / meanSourceWinBps).coerceIn(0.15, 4.0)
                // Smooth logarithmic mapping centered at 1.0 so spikes boost to 1.45x and static HUDs drop to 0.55x.
                val mapped = 1.0 + 0.42 * ln(rel)
                mapped.toFloat().coerceIn(MIN_SCENE_MULTIPLIER, MAX_SCENE_MULTIPLIER)
            }
        }

        // Normalize if time-weighted average would exceed baseTargetBps or absoluteCeilingBps (guarantees avg < source!).
        val unnormalizedWeightedSum = windows.indices.sumOf { i ->
            (baseTargetBps.toDouble() * rawMultipliers[i]) * windows[i].durationUs.toDouble()
        }
        val totalDur = windows.sumOf { it.durationUs }.coerceAtLeast(1L).toDouble()
        val unnormalizedAvg = unnormalizedWeightedSum / totalDur
        val maxAllowedAverage = min(baseTargetBps.toDouble() * 1.03, absoluteCeilingBps.toDouble())
        val normScale = if (unnormalizedAvg > maxAllowedAverage && unnormalizedAvg > 1.0) {
            (maxAllowedAverage / unnormalizedAvg).toFloat()
        } else {
            1.0f
        }

        val scheduledWindows = windows.mapIndexed { idx, w ->
            val mult = (rawMultipliers[idx] * normScale).coerceIn(MIN_SCENE_MULTIPLIER, MAX_SCENE_MULTIPLIER)
            val target = (baseTargetBps * mult).roundToInt()
                .toLong()
                .coerceIn(encoderCap.minBitrateBps.toLong(), absoluteCeilingBps)
                .toInt()
            SceneBitrateWindow(
                windowIndex = w.windowIndex,
                startUs = w.startUs,
                endUs = w.endUs,
                complexityMultiplier = mult,
                targetBitrateBps = target
            )
        }

        val finalWeightedAvg = (scheduledWindows.sumOf { w ->
            w.targetBitrateBps.toLong() * max(1L, w.endUs - w.startUs)
        } / windows.sumOf { max(1L, it.endUs - it.startUs) }.coerceAtLeast(1L)).toInt()

        return SceneBitrateSchedule(
            baseTargetBitrateBps = baseTargetBps,
            averageTargetBitrateBps = finalWeightedAvg,
            sourceVideoBitrateBps = sourceVideoBitrateBps,
            lowSourceBitrateWarning = lowSourceBitrateWarning,
            windows = scheduledWindows
        )
    }

    /**
     * Builds the ordered hardware encoder fallback ladder:
     * 1) High/Main Profile + B-frames (API 29+) + VBR + 4s GOP
     * 2) High/Main Profile + 0 B-frames + VBR + 4s GOP
     * 3) Baseline/Default Profile + 0 B-frames + Default bitrate mode + 4s GOP
     * 4) If primary was HEVC and hardware AVC exists, automatic fallback to AVC ladder.
     */
    fun buildEncoderAttempts(
        primaryCap: EncoderCapSpec,
        fallbackAvcCap: EncoderCapSpec?,
        sourceWidth: Int,
        sourceHeight: Int,
        sourceFps: Float,
        preset: CompressPreset,
        primaryTargetWidth: Int,
        primaryTargetHeight: Int,
        primaryTargetFps: Int,
        primaryBaseBitrateBps: Int,
        sourceVideoBitrateBps: Long,
        windows: List<SampleWindow>,
        sdkInt: Int
    ): List<EncoderAttemptSpec> {
        val attempts = ArrayList<EncoderAttemptSpec>()

        fun appendForCap(
            cap: EncoderCapSpec,
            width: Int,
            height: Int,
            fps: Int,
            bitrateBps: Int
        ) {
            val isHevc = cap.mime.equals(MIME_HEVC, ignoreCase = true)
            val preferredProfile = if (isHevc) {
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
            } else {
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            }
            val profileSupported = preferredProfile in cap.supportedProfiles
            val allowBFrames = sdkInt >= 29

            if (allowBFrames && profileSupported) {
                attempts.add(
                    EncoderAttemptSpec(
                        mime = cap.mime,
                        codecName = cap.codecName,
                        width = width,
                        height = height,
                        fps = fps,
                        bitrateBps = bitrateBps,
                        iFrameIntervalSec = DEFAULT_GOP_SECONDS,
                        useVbr = cap.supportsVbr,
                        profile = preferredProfile,
                        maxBFrames = 1
                    )
                )
            }
            if (profileSupported) {
                attempts.add(
                    EncoderAttemptSpec(
                        mime = cap.mime,
                        codecName = cap.codecName,
                        width = width,
                        height = height,
                        fps = fps,
                        bitrateBps = bitrateBps,
                        iFrameIntervalSec = DEFAULT_GOP_SECONDS,
                        useVbr = cap.supportsVbr,
                        profile = preferredProfile,
                        maxBFrames = 0
                    )
                )
            }
            if (allowBFrames && !profileSupported && isHevc) {
                attempts.add(
                    EncoderAttemptSpec(
                        mime = cap.mime,
                        codecName = cap.codecName,
                        width = width,
                        height = height,
                        fps = fps,
                        bitrateBps = bitrateBps,
                        iFrameIntervalSec = DEFAULT_GOP_SECONDS,
                        useVbr = cap.supportsVbr,
                        profile = null,
                        maxBFrames = 1
                    )
                )
            }
            attempts.add(
                EncoderAttemptSpec(
                    mime = cap.mime,
                    codecName = cap.codecName,
                    width = width,
                    height = height,
                    fps = fps,
                    bitrateBps = bitrateBps,
                    iFrameIntervalSec = DEFAULT_GOP_SECONDS,
                    useVbr = false,
                    profile = null,
                    maxBFrames = 0
                )
            )
        }

        appendForCap(primaryCap, primaryTargetWidth, primaryTargetHeight, primaryTargetFps, primaryBaseBitrateBps)

        if (primaryCap.mime.equals(MIME_HEVC, ignoreCase = true) && fallbackAvcCap != null) {
            val maxShortCap = if (preset == CompressPreset.PLATFORM_HD) PLATFORM_HD_MAX_SHORT_SIDE else 0
            val (avcW, avcH) = computeTargetDimensions(sourceWidth, sourceHeight, maxShortCap, fallbackAvcCap)
            val avcFps = computeTargetFps(sourceFps, preset, avcW, avcH, fallbackAvcCap)
            val avcSchedule = buildSceneBitrateSchedule(
                preset = preset,
                mime = MIME_AVC,
                targetWidth = avcW,
                targetHeight = avcH,
                targetFps = avcFps,
                sourceVideoBitrateBps = sourceVideoBitrateBps,
                encoderCap = fallbackAvcCap,
                windows = windows
            )
            appendForCap(fallbackAvcCap, avcW, avcH, avcFps, avcSchedule.baseTargetBitrateBps)
        }

        return attempts.distinct()
    }

    /**
     * Full pure planning entry point for any preset, source video, hardware capabilities, and Android API level.
     */
    fun plan(
        source: SourceVideoMeta,
        preset: CompressPreset,
        hevcCap: EncoderCapSpec?,
        avcCap: EncoderCapSpec?,
        windows: List<SampleWindow>,
        sdkInt: Int
    ): VideoCompressPlan {
        val wantsHevc = preset == CompressPreset.VISUALLY_LOSSLESS || preset == CompressPreset.PLATFORM_HD
        val primaryCap = when {
            wantsHevc && hevcCap != null -> hevcCap
            avcCap != null -> avcCap
            hevcCap != null -> hevcCap
            else -> throw IllegalStateException("No hardware video encoder available")
        }
        val fellBackToAvc = wantsHevc && !primaryCap.mime.equals(MIME_HEVC, ignoreCase = true)

        val maxShortCap = if (preset == CompressPreset.PLATFORM_HD) PLATFORM_HD_MAX_SHORT_SIDE else 0
        val (targetW, targetH) = computeTargetDimensions(
            sourceWidth = source.encodedWidth,
            sourceHeight = source.encodedHeight,
            maxShortSideCap = maxShortCap,
            encoderCap = primaryCap
        )
        val targetFps = computeTargetFps(
            sourceFps = source.frameRate,
            preset = preset,
            targetWidth = targetW,
            targetHeight = targetH,
            encoderCap = primaryCap
        )
        val shouldDecimate = source.frameRate > targetFps + 1.2f

        val schedule = buildSceneBitrateSchedule(
            preset = preset,
            mime = primaryCap.mime,
            targetWidth = targetW,
            targetHeight = targetH,
            targetFps = targetFps,
            sourceVideoBitrateBps = source.estimatedVideoBitrateBps,
            encoderCap = primaryCap,
            windows = windows
        )

        val attempts = buildEncoderAttempts(
            primaryCap = primaryCap,
            fallbackAvcCap = avcCap,
            sourceWidth = source.encodedWidth,
            sourceHeight = source.encodedHeight,
            sourceFps = source.frameRate,
            preset = preset,
            primaryTargetWidth = targetW,
            primaryTargetHeight = targetH,
            primaryTargetFps = targetFps,
            primaryBaseBitrateBps = schedule.baseTargetBitrateBps,
            sourceVideoBitrateBps = source.estimatedVideoBitrateBps,
            windows = windows,
            sdkInt = sdkInt
        )

        return VideoCompressPlan(
            preset = preset,
            selectedMime = primaryCap.mime,
            fellBackToAvc = fellBackToAvc,
            targetEncodedWidth = targetW,
            targetEncodedHeight = targetH,
            rotationDegrees = source.rotationDegrees,
            targetFps = targetFps,
            shouldDecimateFps = shouldDecimate,
            schedule = schedule,
            encoderAttempts = attempts
        )
    }

    /**
     * Jitter-tolerant uniform frame decimator (e.g. 120 FPS -> 60 FPS keeps every 2nd frame uniformly
     * even under VFR microsecond jitter, with strictly monotonic timestamps).
     */
    class FrameRateDecimator(
        sourceFps: Float,
        targetFps: Int
    ) {
        private val passthrough = sourceFps <= targetFps + 1.2f || targetFps <= 0
        private val stepUs = if (targetFps > 0) 1_000_000.0 / targetFps.toDouble() else 0.0
        private val earlyToleranceUs = stepUs * 0.25
        private var initialized = false
        private var nextSlotUs = 0.0
        var lastKeptPtsUs: Long = Long.MIN_VALUE
            private set

        fun shouldKeep(ptsUs: Long): Boolean {
            if (ptsUs <= lastKeptPtsUs) return false
            if (!initialized) {
                initialized = true
                lastKeptPtsUs = ptsUs
                nextSlotUs = ptsUs.toDouble() + stepUs
                return true
            }
            if (passthrough) {
                lastKeptPtsUs = ptsUs
                return true
            }
            if (ptsUs.toDouble() + earlyToleranceUs >= nextSlotUs) {
                lastKeptPtsUs = ptsUs
                nextSlotUs += stepUs
                if (ptsUs.toDouble() > nextSlotUs + stepUs) {
                    nextSlotUs = ptsUs.toDouble() + stepUs
                }
                return true
            }
            return false
        }
    }

    /**
     * Normalizes encoder output timestamps for MediaMuxer:
     * - When maxBFrames == 0, enforces strictly monotonic PTS.
     * - When maxBFrames > 0 (API 29+), preserves B-frame composition order while clamping >= 0 and avoiding exact collisions.
     */
    class MuxerPtsNormalizer(private val hasBFrames: Boolean) {
        private var lastPtsUs = -1L
        private val recentBFramePts = HashSet<Long>(16)
        private val recentQueue = ArrayDeque<Long>(16)

        fun normalize(rawPtsUs: Long): Long {
            val nonNegative = rawPtsUs.coerceAtLeast(0L)
            if (!hasBFrames) {
                val next = if (nonNegative <= lastPtsUs) lastPtsUs + 1L else nonNegative
                lastPtsUs = next
                return next
            }
            var candidate = nonNegative
            while (candidate in recentBFramePts) {
                candidate += 1L
            }
            if (recentQueue.size >= 16) {
                val evicted = recentQueue.removeFirst()
                recentBFramePts.remove(evicted)
            }
            recentQueue.addLast(candidate)
            recentBFramePts.add(candidate)
            if (candidate > lastPtsUs) lastPtsUs = candidate
            return candidate
        }
    }

    fun isMp4MuxerAudioCompatible(audioMime: String?, sdkInt: Int): Boolean {
        if (audioMime.isNullOrBlank()) return false
        return when (audioMime.lowercase()) {
            MediaFormat.MIMETYPE_AUDIO_AAC.lowercase(),
            MediaFormat.MIMETYPE_AUDIO_AMR_NB.lowercase(),
            MediaFormat.MIMETYPE_AUDIO_AMR_WB.lowercase() -> true
            MediaFormat.MIMETYPE_AUDIO_OPUS.lowercase() -> sdkInt >= 29
            else -> false
        }
    }

    fun buildExportBaseName(originalDisplayName: String, suffixLabel: String): String {
        val rawBase = originalDisplayName.substringBeforeLast('.', originalDisplayName)
        val cleanBase = rawBase.map { ch ->
            if (ch < ' ' || ch in "\\/:*?\"<>|") '_' else ch
        }.joinToString("").trim().trim('.').take(56).ifBlank { "Video" }
        val cleanSuffix = suffixLabel.map { ch ->
            if (ch < ' ' || ch in "\\/:*?\"<>|") '_' else ch
        }.joinToString("").trim().ifBlank { "Slim" }
        return "${cleanBase}_QingLu_$cleanSuffix"
    }

    fun summarizeSizeComparison(sourceBytes: Long, outputBytes: Long): SizeComparisonSummary {
        if (sourceBytes <= 0L || outputBytes <= 0L || outputBytes >= sourceBytes) {
            return SizeComparisonSummary(
                sourceBytes = sourceBytes,
                outputBytes = outputBytes,
                didShrink = false,
                savedBytes = 0L,
                savedPercent = 0
            )
        }
        val saved = sourceBytes - outputBytes
        val pct = ((saved * 100.0) / sourceBytes.toDouble()).roundToInt().coerceIn(1, 99)
        return SizeComparisonSummary(
            sourceBytes = sourceBytes,
            outputBytes = outputBytes,
            didShrink = true,
            savedBytes = saved,
            savedPercent = pct
        )
    }
}
