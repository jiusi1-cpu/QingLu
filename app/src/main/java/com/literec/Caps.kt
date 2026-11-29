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
            .filter { it.isEncoder }
            .sortedBy { if (hardware(it)) 0 else 1 }
    }

    private fun hardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated && !info.isSoftwareOnly
        return !info.name.startsWith("OMX.google.", ignoreCase = true) &&
            !info.name.startsWith("c2.android.", ignoreCase = true) &&
            info.name.contains('.') && !info.name.contains(".sw.", ignoreCase = true)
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

    fun size(native: Point, shortSide: Int, orient: Int, v: MediaCodecInfo.VideoCapabilities?): Pair<Int, Int> =
        size(native, shortSide, orient, v, Int.MAX_VALUE)

    private fun size(
        native: Point, shortSide: Int, orient: Int, v: MediaCodecInfo.VideoCapabilities?, longSide: Int
    ): Pair<Int, Int> {
        val short = min(native.x, native.y)
        val long = max(native.x, native.y)
        val scale = minOf(1.0, if (shortSide > 0) shortSide.toDouble() / short else 1.0, longSide.toDouble() / long)
        val sh = (short * scale + 1e-6).toInt()
        val lo = (long * scale + 1e-6).toInt()
        val portrait = orient == 1 || (orient == 0 && native.x <= native.y)
        val w = if (portrait) sh else lo
        val h = if (portrait) lo else sh
        // Android reports power-of-two codec alignments. The larger alignment satisfies both.
        val wa = max(16, v?.widthAlignment ?: 16)
        val ha = max(16, v?.heightAlignment ?: 16)
        return (w / wa * wa) to (h / ha * ha)
    }

    fun candidates(ctx: Context, p: Prefs): List<Cand> {
        val native = screenSize(ctx)
        val requestedMime = if (p.hevc) HEVC else AVC
        val out = ArrayList<Cand>()
        val (requestedWidth, requestedHeight) = size(native, p.resolution, p.orientation, null)
        val requestedShort = min(requestedWidth, requestedHeight)
        val requestedLong = max(requestedWidth, requestedHeight)

        fun append(
            mime: String, short: Int, long: Int, fps: Int, hardwareOnly: Boolean, conservative: Boolean = false
        ) {
            for (codec in encoders) {
                if (hardwareOnly != hardware(codec)) continue
                val caps = capabilities(codec, mime) ?: continue
                val (w, h) = size(native, short, p.orientation, caps, long)
                if (w <= 0 || h <= 0) continue
                val supported = runCatching { caps.areSizeAndRateSupported(w, h, fps.toDouble()) }.getOrDefault(false)
                if (!supported) continue
                val bpp = if (mime == HEVC) 0.045 else 0.07
                val bitrate = if (p.bitrateMbps > 0) p.bitrateMbps * 1_000_000L
                    else (w.toLong() * h * fps * bpp).toLong().coerceIn(2_000_000L, 60_000_000L)
                val bounded = if (conservative) {
                    val fallbackBps = (w.toLong() * h * fps * 0.11).toLong().coerceIn(750_000L, 12_000_000L)
                    min(bitrate, fallbackBps)
                } else bitrate
                val effectiveBps = bounded.coerceIn(caps.bitrateRange.lower.toLong(), caps.bitrateRange.upper.toLong()).toInt()
                val requested = mime == requestedMime && w == requestedWidth && h == requestedHeight &&
                    fps == p.fps && (p.bitrateMbps <= 0 || effectiveBps.toLong() == bitrate)
                out.add(Cand(codec, mime, w, h, fps, effectiveBps, requested))
            }
        }

        append(requestedMime, p.resolution, Int.MAX_VALUE, p.fps, true)
        val rates = listOf(min(p.fps, 60), min(p.fps, 30)).distinct()
        val fallbackSizes = listOf(1080 to 1920, 720 to 1280, 480 to 854)
        for (hardware in listOf(true, false)) {
            for (fps in rates) {
                for ((short, long) in fallbackSizes) {
                    append(AVC, min(short, requestedShort), min(long, requestedLong), fps, hardware, conservative = true)
                }
            }
        }
        return out.distinctBy { listOf(it.codec.name, it.mime, it.w, it.h, it.fps, it.bitrate) }
    }

    fun describe(context: Context): String {
        fun one(name: String, mime: String): String {
            val v = video(mime) ?: return context.getString(R.string.settings_encoder_missing, name)
            return context.getString(R.string.settings_encoder_limits, name, v.supportedWidths.upper, v.supportedHeights.upper)
        }
        return one("H.264", AVC) + "\n" + one("H.265", HEVC)
    }
}
