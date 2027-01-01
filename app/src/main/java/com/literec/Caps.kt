package com.literec

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import kotlin.math.max
import kotlin.math.min

/** Turns a requested recording preset into an ordered list of encoder configurations. */
object Caps {
    const val AVC = MediaFormat.MIMETYPE_VIDEO_AVC
    const val HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC
    class NoHardwareEncoder : IllegalStateException("No compatible hardware video encoder")

    class Cand(
        val codec: MediaCodecInfo,
        val mime: String,
        val w: Int,
        val h: Int,
        val fps: Int,
        val bitrate: Int,
        val requested: Boolean
    ) {
        val label get() = "${w}×$h · $fps FPS · ${if (mime == HEVC) "H.265" else "H.264"}"
    }

    private val encoders by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && hardware(it) }
    }

    private fun hardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated && !info.isSoftwareOnly
        return (info.name.startsWith("OMX.", ignoreCase = true) || info.name.startsWith("c2.", ignoreCase = true)) &&
            !info.name.startsWith("OMX.google.", ignoreCase = true) &&
            !info.name.startsWith("c2.android.", ignoreCase = true) &&
            !info.name.startsWith("c2.google.", ignoreCase = true) &&
            !info.name.startsWith("OMX.ffmpeg.", ignoreCase = true) &&
            !info.name.startsWith("OMX.PV.", ignoreCase = true) &&
            !info.name.contains(".sw.", ignoreCase = true)
    }

    private fun capabilities(info: MediaCodecInfo, mime: String): MediaCodecInfo.VideoCapabilities? {
        if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) return null
        return try {
            val cap = info.getCapabilitiesForType(mime)
            if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in cap.colorFormats) cap.videoCapabilities
            else null
        } catch (_: RuntimeException) { null }
    }

    fun video(mime: String): MediaCodecInfo.VideoCapabilities? =
        runCatching { encoders.firstNotNullOfOrNull { capabilities(it, mime) } }.getOrNull()

    @Suppress("DEPRECATION")
    fun screenSize(ctx: Context): Point {
        val metrics = DisplayMetrics().apply { setTo(ctx.resources.displayMetrics) }
        val display = ctx.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return Point(metrics.widthPixels, metrics.heightPixels)
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = runCatching {
                val displayContext = ctx.createDisplayContext(display)
                val windowContext = displayContext.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                windowContext.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            }.getOrNull()
            if (bounds != null && !bounds.isEmpty) return Point(bounds.width(), bounds.height())
        }
        runCatching { display.getRealMetrics(metrics) }
        return Point(metrics.widthPixels, metrics.heightPixels)
    }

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

    internal fun effectiveAlignment(minimumAlignment: Int, codecAlignment: Int): Int {
        val base = max(2, minimumAlignment)
        val reported = max(2, codecAlignment)
        return (base / gcd(base, reported)) * reported
    }

    fun size(native: Point, shortSide: Int, orient: Int, v: MediaCodecInfo.VideoCapabilities?): Pair<Int, Int> =
        size(native, shortSide, orient, v, Int.MAX_VALUE)

    private fun size(
        native: Point, shortSide: Int, orient: Int, v: MediaCodecInfo.VideoCapabilities?, longSide: Int,
        minimumAlignment: Int = 16
    ): Pair<Int, Int> {
        val short = min(native.x, native.y)
        val long = max(native.x, native.y)
        if (short <= 0) return 0 to 0
        val scale = minOf(1.0, if (shortSide > 0) shortSide.toDouble() / short else 1.0, longSide.toDouble() / long)
        val sh = (short * scale + 1e-6).toInt()
        val lo = (long * scale + 1e-6).toInt()
        val portrait = orient == 1 || (orient == 0 && native.x <= native.y)
        val w = if (portrait) sh else lo
        val h = if (portrait) lo else sh
        val wa = effectiveAlignment(minimumAlignment, v?.widthAlignment ?: 2)
        val ha = effectiveAlignment(minimumAlignment, v?.heightAlignment ?: 2)
        return (w / wa * wa) to (h / ha * ha)
    }

    fun candidates(ctx: Context, p: Prefs): List<Cand> {
        val native = screenSize(ctx)
        val useHevc = AndroidCompatPolicy.resolveEffectiveHevc(p.hevc, video(HEVC) != null)
        val requestedMime = if (useHevc) HEVC else AVC
        val out = ArrayList<Cand>()
        val (requestedWidth, requestedHeight) = size(native, p.resolution, p.orientation, null)
        val requestedShort = min(requestedWidth, requestedHeight)
        val requestedLong = max(requestedWidth, requestedHeight)
        val (nativeAlignedWidth, nativeAlignedHeight) =
            size(native, p.resolution, p.orientation, null, Int.MAX_VALUE, minimumAlignment = 2)
        val maximumShort = min(nativeAlignedWidth, nativeAlignedHeight)
        val maximumLong = max(nativeAlignedWidth, nativeAlignedHeight)

        fun append(
            mime: String, short: Int, long: Int, fps: Int, conservative: Boolean = false,
            minimumAlignment: Int = 16, explicitBitrateBps: Long = -1L
        ) {
            for (codec in encoders) {
                val caps = capabilities(codec, mime) ?: continue
                val (w, h) = size(native, short, p.orientation, caps, long, minimumAlignment)
                if (w <= 0 || h <= 0) continue
                val supported = DeviceRecordingCapabilities.supportsVideoCapabilities(caps, w, h, fps)
                if (!supported) continue
                val bpp = if (mime == HEVC) 0.045 else 0.07
                val bitrate = when {
                    explicitBitrateBps > 0L -> explicitBitrateBps
                    p.bitrateMbps > 0 -> p.bitrateMbps * 1_000_000L
                    else -> (w.toLong() * h * fps * bpp).toLong().coerceIn(2_000_000L, 60_000_000L)
                }
                val bounded = if (conservative) {
                    val fallbackBps = (w.toLong() * h * fps * 0.11).toLong().coerceIn(750_000L, 12_000_000L)
                    min(bitrate, fallbackBps)
                } else bitrate
                val effectiveBps = bounded.coerceIn(caps.bitrateRange.lower.toLong(), caps.bitrateRange.upper.toLong()).toInt()
                val requested = explicitBitrateBps <= 0L && mime == requestedMime &&
                    w == requestedWidth && h == requestedHeight &&
                    fps == p.fps && (p.bitrateMbps <= 0 || effectiveBps.toLong() == bitrate)
                out.add(Cand(codec, mime, w, h, fps, effectiveBps, requested))
            }
        }

        append(requestedMime, p.resolution, Int.MAX_VALUE, p.fps)
        if (requestedMime != AVC) append(AVC, p.resolution, Int.MAX_VALUE, p.fps)
        for (fallbackFps in listOf(144, 120, 90, 60).filter { it < p.fps }) {
            append(requestedMime, p.resolution, Int.MAX_VALUE, fallbackFps)
            if (requestedMime != AVC) append(AVC, p.resolution, Int.MAX_VALUE, fallbackFps)
        }
        // Guaranteed baseline watchdog fallback candidate: H.264 + 1080p + 60 FPS + 15 Mbps
        append(
            mime = AVC,
            short = ZeroFrameWatchdogPolicy.FALLBACK_SHORT_SIDE,
            long = Int.MAX_VALUE,
            fps = ZeroFrameWatchdogPolicy.FALLBACK_FPS,
            conservative = false,
            minimumAlignment = 16,
            explicitBitrateBps = ZeroFrameWatchdogPolicy.FALLBACK_BITRATE_BPS.toLong()
        )
        val rates = listOf(60, min(p.fps, 60), min(p.fps, 30), min(p.fps, 24)).distinct()
        val fallbackSizes = listOf(1080 to 1920, 720 to 1280, 480 to 854)
        for (fps in rates) {
            for ((short, long) in fallbackSizes) {
                append(AVC, min(short, requestedShort), min(long, requestedLong), fps, conservative = true)
                // Some legacy vendors accept the reported codec alignment (even >= 2) without 16px rounding.
                append(AVC, min(short, maximumShort), min(long, maximumLong), fps,
                    conservative = true, minimumAlignment = 2)
            }
        }
        return out.distinctBy { listOf(it.codec.name, it.mime, it.w, it.h, it.fps, it.bitrate) }
    }

    /** Selects baseline H.264 (<= 1080p, <= 60 FPS, <= 15 Mbps) fallback candidates for the 2s zero-frame watchdog. */
    fun watchdogFallbackCandidates(allCandidates: List<Cand>): List<Cand> =
        allCandidates
            .filter {
                it.mime == AVC &&
                    min(it.w, it.h) <= ZeroFrameWatchdogPolicy.FALLBACK_SHORT_SIDE &&
                    it.fps <= ZeroFrameWatchdogPolicy.FALLBACK_FPS
            }
            .map { cand ->
                val clampedBps = min(cand.bitrate, ZeroFrameWatchdogPolicy.FALLBACK_BITRATE_BPS)
                Cand(cand.codec, AVC, cand.w, cand.h, cand.fps, clampedBps, requested = false)
            }
            .sortedWith(
                compareByDescending<Cand> { min(it.w, it.h) == ZeroFrameWatchdogPolicy.FALLBACK_SHORT_SIDE && it.fps == ZeroFrameWatchdogPolicy.FALLBACK_FPS }
                    .thenByDescending { min(it.w, it.h) }
                    .thenByDescending { it.fps }
                    .thenByDescending { it.bitrate }
            )
            .distinctBy { listOf(it.codec.name, it.mime, it.w, it.h, it.fps, it.bitrate) }

    fun describe(context: Context): String {
        fun one(name: String, mime: String): String {
            val v = video(mime) ?: return context.getString(R.string.settings_encoder_missing, name)
            return context.getString(R.string.settings_encoder_limits, name, v.supportedWidths.upper, v.supportedHeights.upper)
        }
        return one("H.264", AVC) + "\n" + one("H.265", HEVC)
    }
}
