package com.literec.compress

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.OpenableColumns
import kotlin.math.max

object VideoCompressProbe {

    fun isHardwareCodec(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 29) {
            return info.isHardwareAccelerated && !info.isSoftwareOnly
        }
        val name = info.name
        return (name.startsWith("OMX.", ignoreCase = true) || name.startsWith("c2.", ignoreCase = true)) &&
            !name.startsWith("OMX.google.", ignoreCase = true) &&
            !name.startsWith("c2.android.", ignoreCase = true) &&
            !name.startsWith("c2.google.", ignoreCase = true) &&
            !name.startsWith("OMX.ffmpeg.", ignoreCase = true) &&
            !name.startsWith("OMX.PV.", ignoreCase = true) &&
            !name.contains(".sw.", ignoreCase = true)
    }

    fun probeHardwareEncoder(mime: String): EncoderCapSpec? = runCatching {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        for (info in list) {
            if (!info.isEncoder || !isHardwareCodec(info)) continue
            if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
            val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
            if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) continue
            val vc = caps.videoCapabilities ?: continue
            val ec = caps.encoderCapabilities
            val supportsVbr = ec?.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            ) ?: false
            val profiles = caps.profileLevels?.map { it.profile }?.toSet() ?: emptySet()
            val maxFps = vc.supportedFrameRates.upper.coerceIn(24, 240)
            return EncoderCapSpec(
                mime = mime,
                codecName = info.name,
                maxWidth = vc.supportedWidths.upper,
                maxHeight = vc.supportedHeights.upper,
                widthAlignment = max(2, vc.widthAlignment),
                heightAlignment = max(2, vc.heightAlignment),
                minBitrateBps = max(100_000, vc.bitrateRange.lower),
                maxBitrateBps = max(1_000_000, vc.bitrateRange.upper),
                supportsVbr = supportsVbr,
                supportedProfiles = profiles,
                maxSupportedFps = maxFps,
                sizeAndRateChecker = { w, h, fps ->
                    val aw = (w / max(2, vc.widthAlignment)) * max(2, vc.widthAlignment)
                    val ah = (h / max(2, vc.heightAlignment)) * max(2, vc.heightAlignment)
                    val rw = (h / max(2, vc.widthAlignment)) * max(2, vc.widthAlignment)
                    val rh = (w / max(2, vc.heightAlignment)) * max(2, vc.heightAlignment)
                    runCatching {
                        (aw > 0 && ah > 0 && vc.areSizeAndRateSupported(aw, ah, fps.toDouble())) ||
                            (rw > 0 && rh > 0 && vc.areSizeAndRateSupported(rw, rh, fps.toDouble()))
                    }.getOrDefault(true)
                }
            )
        }
        null
    }.getOrNull()

    fun availableStorageBytes(context: Context): Long = runCatching {
        val dir = context.externalCacheDir ?: context.cacheDir ?: Environment.getDataDirectory()
        StatFs(dir.absolutePath).availableBytes
    }.getOrDefault(Long.MAX_VALUE)

    private fun readNumberAsFloat(format: MediaFormat, key: String): Float? {
        if (!format.containsKey(key)) return null
        return runCatching { format.getInteger(key).toFloat() }.getOrNull()
            ?: runCatching { format.getFloat(key) }.getOrNull()
    }

    private fun readNumberAsLong(format: MediaFormat, key: String): Long? {
        if (!format.containsKey(key)) return null
        return runCatching { format.getLong(key) }.getOrNull()
            ?: runCatching { format.getInteger(key).toLong() }.getOrNull()
    }

    fun inspectSource(context: Context, uri: Uri): SourceVideoMeta? {
        val resolver = context.contentResolver
        var displayName = "Video.mp4"
        var sizeBytes = -1L
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx).ifBlank { displayName }
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        if (sizeBytes <= 0L) {
            sizeBytes = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }.getOrDefault(-1L)
        }

        var encodedWidth = 0
        var encodedHeight = 0
        var rotation = 0
        var durationUs = 0L
        var frameRate = 0f
        var videoMime = ""
        var audioMime: String? = null
        var audioBitrateBps = 0L
        val samplePtsForFps = ArrayList<Long>(96)

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            var videoTrack = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (videoTrack < 0 && mime.startsWith("video/")) {
                    videoTrack = i
                    videoMime = mime
                    encodedWidth = runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
                    encodedHeight = runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
                    durationUs = readNumberAsLong(format, MediaFormat.KEY_DURATION) ?: 0L
                    frameRate = readNumberAsFloat(format, MediaFormat.KEY_FRAME_RATE) ?: 0f
                    if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                        rotation = runCatching { format.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
                    }
                } else if (audioMime == null && mime.startsWith("audio/")) {
                    audioMime = mime
                    audioBitrateBps = readNumberAsLong(format, MediaFormat.KEY_BIT_RATE)?.coerceAtLeast(0L) ?: 128_000L
                }
            }
            if (videoTrack < 0) return null

            // Quick ~90-sample peek (< 3ms) to measure real VFR/high-FPS rate if KEY_FRAME_RATE is absent or inaccurate.
            extractor.selectTrack(videoTrack)
            var count = 0
            while (count < 90) {
                val t = extractor.sampleTime
                if (t < 0L) break
                samplePtsForFps.add(t)
                count++
                if (!extractor.advance()) break
            }
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { extractor.release() }
        }

        // Fallback to MediaMetadataRetriever when container omits track duration or rotation in MediaExtractor.
        if (durationUs <= 0L || encodedWidth <= 0 || encodedHeight <= 0 || rotation == 0) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, uri)
                if (durationUs <= 0L) {
                    val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    durationUs = ms * 1_000L
                }
                if (encodedWidth <= 0) {
                    encodedWidth = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                }
                if (encodedHeight <= 0) {
                    encodedHeight = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                }
                val mmrRot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rotation == 0 && mmrRot != 0) rotation = mmrRot
            } catch (_: Exception) {
            } finally {
                runCatching { mmr.release() }
            }
        }

        val normalizedRot = ((rotation % 360) + 360) % 360
        val measuredFps = VideoCompressPlanner.estimateFpsFromSampleTimes(samplePtsForFps, frameRate)
        val effectiveFps = if (frameRate >= 1f && samplePtsForFps.size < 8) {
            frameRate
        } else if (measuredFps > frameRate + 5f || frameRate < 1f) {
            measuredFps
        } else {
            frameRate
        }

        val durationMs = (durationUs / 1_000L).coerceAtLeast(if (durationUs > 0L) 1L else 0L)
        if (encodedWidth <= 0 || encodedHeight <= 0 || durationMs <= 0L) return null

        val totalContainerBps = if (sizeBytes > 0L && durationUs > 0L) {
            (sizeBytes * 8_000_000L) / durationUs
        } else {
            0L
        }
        val estimatedVideoBps = (totalContainerBps - audioBitrateBps).coerceAtLeast(totalContainerBps * 85 / 100)

        return SourceVideoMeta(
            displayName = displayName,
            sizeBytes = sizeBytes.coerceAtLeast(0L),
            durationMs = durationMs,
            encodedWidth = encodedWidth,
            encodedHeight = encodedHeight,
            rotationDegrees = normalizedRot,
            frameRate = effectiveFps.coerceIn(1f, 240f),
            videoMime = videoMime,
            audioMime = audioMime,
            estimatedVideoBitrateBps = estimatedVideoBps
        )
    }

    data class PreScanResult(
        val windows: List<SampleWindow>,
        val measuredVideoBitrateBps: Long,
        val totalVideoSamples: Int
    )

    /**
     * Zero-decode sample size curve pre-scan using pure MediaExtractor traversal.
     */
    fun preScanVideoComplexity(
        context: Context,
        uri: Uri,
        durationMs: Long,
        cancelled: () -> Boolean,
        onProgress: ((Int) -> Unit)? = null
    ): PreScanResult {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            var videoTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    break
                }
            }
            if (videoTrack < 0) return PreScanResult(emptyList(), 0L, 0)
            val trackFormat = extractor.getTrackFormat(videoTrack)
            extractor.selectTrack(videoTrack)

            val legacyScratch = if (Build.VERSION.SDK_INT < 28) {
                val maxIn = if (trackFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    runCatching { trackFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(0)
                } else {
                    0
                }
                java.nio.ByteBuffer.allocateDirect(max(2 * 1024 * 1024, maxIn))
            } else {
                null
            }

            val totalDurationUs = max(1L, durationMs * 1_000L)
            val acc = VideoCompressPlanner.WindowAccumulator()
            var step = 0
            var lastReportedPct = -1
            while (!cancelled() && !Thread.currentThread().isInterrupted) {
                val ptsUs = extractor.sampleTime
                if (ptsUs < 0L) break
                val size = if (Build.VERSION.SDK_INT >= 28) {
                    extractor.sampleSize.toInt()
                } else {
                    val buf = checkNotNull(legacyScratch)
                    buf.clear()
                    extractor.readSampleData(buf, 0)
                }
                if (size > 0) {
                    acc.addSample(ptsUs, size)
                }
                if (++step % 240 == 0 && onProgress != null) {
                    val pct = ((ptsUs * 100L) / totalDurationUs).toInt().coerceIn(0, 100)
                    if (pct != lastReportedPct) {
                        lastReportedPct = pct
                        onProgress(pct)
                    }
                }
                if (!extractor.advance()) break
            }
            val windows = acc.build(totalDurationUs)
            val measuredBps = if (acc.totalBytes > 0L) {
                (acc.totalBytes * 8_000_000L) / totalDurationUs
            } else {
                0L
            }
            return PreScanResult(
                windows = windows,
                measuredVideoBitrateBps = measuredBps,
                totalVideoSamples = acc.totalFrames
            )
        } finally {
            runCatching { extractor.release() }
        }
    }
}
