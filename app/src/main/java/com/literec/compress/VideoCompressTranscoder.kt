package com.literec.compress

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.literec.Folders
import com.literec.RecordingCopy
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max

enum class CompressStage {
    PRE_SCAN,
    TRANSCODING,
    SAVING_TO_GALLERY
}

data class CompressExportResult(
    val exportedUri: Uri?,
    val exportedName: String,
    val sourceBytes: Long,
    val outputBytes: Long,
    val comparison: SizeComparisonSummary,
    val usedMime: String,
    val targetWidth: Int,
    val targetHeight: Int,
    val targetFps: Int
)

class CompressCancelledException : InterruptedException("Compression cancelled by user")

object VideoCompressTranscoder {

    private class ConfiguredEncoder(
        val codec: MediaCodec,
        val inputSurface: android.view.Surface,
        val attempt: EncoderAttemptSpec
    )

    fun execute(
        context: Context,
        sourceUri: Uri,
        sourceMeta: SourceVideoMeta,
        preset: CompressPreset,
        exportSuffixLabel: String,
        hevcCap: EncoderCapSpec?,
        avcCap: EncoderCapSpec?,
        cancelled: () -> Boolean,
        onProgress: (CompressStage, Int) -> Unit
    ): CompressExportResult {
        if (cancelled()) throw CompressCancelledException()
        onProgress(CompressStage.PRE_SCAN, 0)

        val scan = VideoCompressProbe.preScanVideoComplexity(
            context = context,
            uri = sourceUri,
            durationMs = sourceMeta.durationMs,
            cancelled = cancelled
        ) { pct ->
            onProgress(CompressStage.PRE_SCAN, (pct * 8) / 100)
        }
        if (cancelled()) throw CompressCancelledException()

        val refinedMeta = if (scan.measuredVideoBitrateBps > 0L) {
            sourceMeta.copy(estimatedVideoBitrateBps = scan.measuredVideoBitrateBps)
        } else {
            sourceMeta
        }

        val plan = VideoCompressPlanner.plan(
            source = refinedMeta,
            preset = preset,
            hevcCap = hevcCap,
            avcCap = avcCap,
            windows = scan.windows,
            sdkInt = Build.VERSION.SDK_INT
        )

        val workDir = File(context.externalCacheDir ?: context.cacheDir, "compress_work")
        if (!workDir.isDirectory && !workDir.mkdirs()) {
            throw IOException("Unable to create temporary workspace")
        }
        val stagedFile = File.createTempFile("ql_compress_", ".mp4", workDir)

        var configuredEncoder: ConfiguredEncoder? = null
        var eglBridge: EglSurfaceBridge? = null
        var decoder: MediaCodec? = null
        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            onProgress(CompressStage.TRANSCODING, 8)
            configuredEncoder = openHardwareEncoderWithFallback(plan.encoderAttempts)
            val activeAttempt = configuredEncoder.attempt
            val encoder = configuredEncoder.codec

            val activeCap = if (activeAttempt.mime.equals(VideoCompressPlanner.MIME_HEVC, ignoreCase = true)) {
                hevcCap ?: avcCap!!
            } else {
                avcCap ?: hevcCap!!
            }
            val activeSchedule = if (
                activeAttempt.mime.equals(plan.selectedMime, ignoreCase = true) &&
                activeAttempt.width == plan.targetEncodedWidth &&
                activeAttempt.height == plan.targetEncodedHeight &&
                activeAttempt.fps == plan.targetFps
            ) {
                plan.schedule
            } else {
                VideoCompressPlanner.buildSceneBitrateSchedule(
                    preset = preset,
                    mime = activeAttempt.mime,
                    targetWidth = activeAttempt.width,
                    targetHeight = activeAttempt.height,
                    targetFps = activeAttempt.fps,
                    sourceVideoBitrateBps = refinedMeta.estimatedVideoBitrateBps,
                    encoderCap = activeCap,
                    windows = scan.windows
                )
            }

            eglBridge = EglSurfaceBridge(
                encoderInputSurface = configuredEncoder.inputSurface,
                sourceWidth = refinedMeta.encodedWidth,
                sourceHeight = refinedMeta.encodedHeight,
                targetWidth = activeAttempt.width,
                targetHeight = activeAttempt.height
            )

            val vEx = MediaExtractor().also { videoExtractor = it }
            vEx.setDataSource(context, sourceUri, null)
            val videoTrackIndex = findFirstTrack(vEx, "video/")
            if (videoTrackIndex < 0) throw IOException("No video track found")
            vEx.selectTrack(videoTrackIndex)

            val sourceVideoFormat = vEx.getTrackFormat(videoTrackIndex)
            val sourceVideoMime = sourceVideoFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IOException("Missing source video MIME")
            // Keep raw frame orientation in SurfaceTexture and let MediaMuxer.setOrientationHint preserve rotation 1:1.
            sourceVideoFormat.setInteger(MediaFormat.KEY_ROTATION, 0)

            val dec = MediaCodec.createDecoderByType(sourceVideoMime).also { decoder = it }
            dec.configure(sourceVideoFormat, eglBridge.decoderOutputSurface, null, 0)
            dec.start()

            var sourceAudioFormat: MediaFormat? = null
            var audioMaxInputSize = 256 * 1024
            if (VideoCompressPlanner.isMp4MuxerAudioCompatible(refinedMeta.audioMime, Build.VERSION.SDK_INT)) {
                val aEx = MediaExtractor().also { audioExtractor = it }
                runCatching {
                    aEx.setDataSource(context, sourceUri, null)
                    val aTrack = findFirstTrack(aEx, "audio/")
                    if (aTrack >= 0) {
                        aEx.selectTrack(aTrack)
                        val fmt = aEx.getTrackFormat(aTrack)
                        sourceAudioFormat = fmt
                        if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            audioMaxInputSize = max(audioMaxInputSize, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                        }
                    }
                }.onFailure {
                    runCatching { aEx.release() }
                    audioExtractor = null
                    sourceAudioFormat = null
                }
            }

            val mm = MediaMuxer(stagedFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
            if (refinedMeta.rotationDegrees in listOf(90, 180, 270)) {
                mm.setOrientationHint(refinedMeta.rotationDegrees)
            }

            val decimator = VideoCompressPlanner.FrameRateDecimator(refinedMeta.frameRate, activeAttempt.fps)
            val hasBFrames = Build.VERSION.SDK_INT >= 29 && activeAttempt.maxBFrames > 0
            val videoPtsNormalizer = VideoCompressPlanner.MuxerPtsNormalizer(hasBFrames)

            val totalDurationUs = max(1L, refinedMeta.durationMs * 1_000L)
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val muxWriteInfo = MediaCodec.BufferInfo()
            val audioCopyBuf = if (sourceAudioFormat != null) ByteBuffer.allocateDirect(audioMaxInputSize) else null
            val audioWriteInfo = MediaCodec.BufferInfo()

            var muxerVideoTrack = -1
            var muxerAudioTrack = -1
            var audioDone = audioExtractor == null || sourceAudioFormat == null
            var baseAudioPtsUs = -1L
            var lastAudioWrittenPtsUs = -1L

            var baseVideoInputPtsUs = -1L
            var decoderInputDone = false
            var decoderOutputDone = false
            var encoderOutputDone = false
            var waitingFirstVideoKeyframe = true
            var writtenVideoFrames = 0
            var maxSeenEncodedPtsUs = 0L
            var lastAppliedWindowIdx = -1
            var lastAppliedBitrateBps = activeAttempt.bitrateBps
            var lastProgressPct = 8
            var postEosIdlePolls = 0

            fun drainAudioUpTo(limitPtsUs: Long) {
                if (audioDone || !muxerStarted || muxerAudioTrack < 0) return
                val aEx = audioExtractor ?: run { audioDone = true; return }
                val buf = audioCopyBuf ?: run { audioDone = true; return }
                while (!audioDone && !cancelled()) {
                    val sampleTime = aEx.sampleTime
                    if (sampleTime < 0L) {
                        audioDone = true
                        break
                    }
                    if (baseAudioPtsUs < 0L) {
                        baseAudioPtsUs = if (baseVideoInputPtsUs >= 0L) minOf(baseVideoInputPtsUs, sampleTime) else sampleTime
                    }
                    val relAudioPts = (sampleTime - baseAudioPtsUs).coerceAtLeast(0L)
                    if (relAudioPts > limitPtsUs) break
                    if ((aEx.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                        audioDone = true
                        break
                    }
                    buf.clear()
                    val n = aEx.readSampleData(buf, 0)
                    if (n < 0) {
                        audioDone = true
                        break
                    }
                    if (n > 0) {
                        val safePts = if (relAudioPts <= lastAudioWrittenPtsUs) lastAudioWrittenPtsUs + 1L else relAudioPts
                        lastAudioWrittenPtsUs = safePts
                        val flags = if ((aEx.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        audioWriteInfo.set(0, n, safePts, flags)
                        audioWriteInfo.offset = 0
                        audioWriteInfo.size = n
                        audioWriteInfo.presentationTimeUs = safePts
                        audioWriteInfo.flags = flags
                        mm.writeSampleData(muxerAudioTrack, buf, audioWriteInfo)
                    }
                    if (!aEx.advance()) {
                        audioDone = true
                        break
                    }
                }
            }

            fun drainEncoder(timeoutUs: Long) {
                while (!encoderOutputDone && !cancelled()) {
                    val outIdx = encoder.dequeueOutputBuffer(encInfo, timeoutUs)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (decoderOutputDone && timeoutUs > 0L) {
                                postEosIdlePolls++
                                if (postEosIdlePolls >= 600 && writtenVideoFrames > 0) {
                                    encoderOutputDone = true
                                }
                            }
                            break
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(!muxerStarted) { "Encoder format changed twice" }
                            muxerVideoTrack = mm.addTrack(encoder.outputFormat)
                            val aFmt = sourceAudioFormat
                            if (aFmt != null) {
                                muxerAudioTrack = runCatching { mm.addTrack(aFmt) }.getOrDefault(-1)
                                if (muxerAudioTrack < 0) audioDone = true
                            }
                            mm.start()
                            muxerStarted = true
                        }
                        outIdx >= 0 -> {
                            postEosIdlePolls = 0
                            try {
                                val isConfig = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                if (!isConfig && encInfo.size > 0 && muxerStarted) {
                                    val isKey = (encInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    if (!waitingFirstVideoKeyframe || isKey) {
                                        waitingFirstVideoKeyframe = false
                                        val outBuf = encoder.getOutputBuffer(outIdx)
                                        if (outBuf != null) {
                                            val pts = videoPtsNormalizer.normalize(encInfo.presentationTimeUs)
                                            outBuf.position(encInfo.offset)
                                            outBuf.limit(encInfo.offset + encInfo.size)
                                            val cleanFlags = encInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME
                                            muxWriteInfo.set(encInfo.offset, encInfo.size, pts, cleanFlags)
                                            muxWriteInfo.offset = encInfo.offset
                                            muxWriteInfo.size = encInfo.size
                                            muxWriteInfo.presentationTimeUs = pts
                                            muxWriteInfo.flags = cleanFlags
                                            mm.writeSampleData(muxerVideoTrack, outBuf, muxWriteInfo)
                                            writtenVideoFrames++
                                            if (pts > maxSeenEncodedPtsUs) {
                                                maxSeenEncodedPtsUs = pts
                                                drainAudioUpTo(maxSeenEncodedPtsUs + 100_000L)
                                                val pct = (8 + (maxSeenEncodedPtsUs * 86L / totalDurationUs)).toInt().coerceIn(8, 94)
                                                if (pct > lastProgressPct) {
                                                    lastProgressPct = pct
                                                    onProgress(CompressStage.TRANSCODING, pct)
                                                }
                                            }
                                        }
                                    }
                                }
                                if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    encoderOutputDone = true
                                }
                            } finally {
                                encoder.releaseOutputBuffer(outIdx, false)
                            }
                        }
                    }
                    if (timeoutUs > 0L && !decoderOutputDone) break
                }
            }

            while (!encoderOutputDone) {
                if (cancelled() || Thread.currentThread().isInterrupted) {
                    throw CompressCancelledException()
                }

                // 1) Feed up to 4 compressed video samples into hardware decoder without blocking.
                var fedCount = 0
                while (!decoderInputDone && fedCount < 4 && !cancelled()) {
                    val inIdx = dec.dequeueInputBuffer(if (fedCount == 0) 1_500L else 0L)
                    if (inIdx < 0) break
                    val inBuf = dec.getInputBuffer(inIdx)
                    if (inBuf == null) {
                        dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        decoderInputDone = true
                        break
                    }
                    val sampleSize = vEx.readSampleData(inBuf, 0)
                    if (sampleSize < 0) {
                        dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        decoderInputDone = true
                    } else {
                        val rawPts = vEx.sampleTime.coerceAtLeast(0L)
                        if (baseVideoInputPtsUs < 0L) baseVideoInputPtsUs = rawPts
                        val relPts = (rawPts - baseVideoInputPtsUs).coerceAtLeast(0L)
                        dec.queueInputBuffer(inIdx, 0, sampleSize, relPts, 0)
                        fedCount++
                        if (!vEx.advance()) {
                            // Next iteration will hit readSampleData < 0 and emit EOS cleanly.
                        }
                    }
                }

                // 2) Drain any ready encoder outputs before rendering the next frame so InputSurface never stalls.
                drainEncoder(if (decoderOutputDone) 5_000L else 0L)
                if (encoderOutputDone) break

                // 3) Dequeue one decoded frame, apply smart FPS decimation, and render through EGL14/GLES20.
                if (!decoderOutputDone) {
                    val decOut = dec.dequeueOutputBuffer(decInfo, 3_000L)
                    if (decOut >= 0) {
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val hasFrame = decInfo.size > 0
                        val keepFrame = hasFrame && decimator.shouldKeep(decInfo.presentationTimeUs)
                        if (keepFrame) {
                            val ptsUs = decInfo.presentationTimeUs.coerceAtLeast(0L)
                            val winIdx = (ptsUs / VideoCompressPlanner.SCENE_WINDOW_US).toInt()
                            if (winIdx != lastAppliedWindowIdx) {
                                lastAppliedWindowIdx = winIdx
                                val nextBps = activeSchedule.targetBitrateAt(ptsUs)
                                if (nextBps != lastAppliedBitrateBps) {
                                    lastAppliedBitrateBps = nextBps
                                    runCatching {
                                        encoder.setParameters(Bundle().apply {
                                            putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, nextBps)
                                        })
                                    }
                                }
                            }
                            eglBridge.prepareForNewFrame()
                            dec.releaseOutputBuffer(decOut, true)
                            val drawn = eglBridge.awaitAndDraw(ptsUs, cancelled)
                            if (!drawn && cancelled()) throw CompressCancelledException()
                            drainEncoder(0L)
                        } else {
                            dec.releaseOutputBuffer(decOut, false)
                        }
                        if (isEos) {
                            decoderOutputDone = true
                            encoder.signalEndOfInputStream()
                        }
                    }
                }
            }

            if (cancelled()) throw CompressCancelledException()

            // Drain any remaining audio frames up to end of clip.
            if (muxerStarted && muxerAudioTrack >= 0 && !audioDone) {
                drainAudioUpTo(max(maxSeenEncodedPtsUs, totalDurationUs) + 250_000L)
            }

            if (!muxerStarted || writtenVideoFrames <= 0) {
                throw IOException("Transcoding produced 0 video frames")
            }

            muxerStarted = false
            mm.stop()
            mm.release()
            muxer = null

            val outputBytes = stagedFile.length()
            if (outputBytes <= 0L) throw IOException("Compressed output file is empty")

            if (cancelled()) throw CompressCancelledException()
            onProgress(CompressStage.SAVING_TO_GALLERY, 96)

            val exportBase = VideoCompressPlanner.buildExportBaseName(refinedMeta.displayName, exportSuffixLabel)
            val published = publishToGallery(context, stagedFile, exportBase)
            onProgress(CompressStage.SAVING_TO_GALLERY, 100)

            return CompressExportResult(
                exportedUri = published.first,
                exportedName = published.second,
                sourceBytes = refinedMeta.sizeBytes,
                outputBytes = outputBytes,
                comparison = VideoCompressPlanner.summarizeSizeComparison(refinedMeta.sizeBytes, outputBytes),
                usedMime = activeAttempt.mime,
                targetWidth = if (refinedMeta.rotationDegrees == 90 || refinedMeta.rotationDegrees == 270) activeAttempt.height else activeAttempt.width,
                targetHeight = if (refinedMeta.rotationDegrees == 90 || refinedMeta.rotationDegrees == 270) activeAttempt.width else activeAttempt.height,
                targetFps = activeAttempt.fps
            )
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { eglBridge?.release() }
            runCatching { configuredEncoder?.inputSurface?.release() }
            runCatching { configuredEncoder?.codec?.stop() }
            runCatching { configuredEncoder?.codec?.release() }
            runCatching { videoExtractor?.release() }
            runCatching { audioExtractor?.release() }
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { stagedFile.delete() }
        }
    }

    private fun findFirstTrack(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }

    private fun resolveHighestSupportedLevel(codecName: String?, mime: String, profile: Int): Int? = runCatching {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val target = infos.firstOrNull { info ->
            info.isEncoder && (codecName == null || info.name == codecName) &&
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        } ?: return null
        val caps = target.getCapabilitiesForType(mime)
        caps.profileLevels
            ?.filter { it.profile == profile }
            ?.maxOfOrNull { it.level }
    }.getOrNull()

    private fun openHardwareEncoderWithFallback(attempts: List<EncoderAttemptSpec>): ConfiguredEncoder {
        var lastError: Exception? = null
        for (attempt in attempts) {
            var codec: MediaCodec? = null
            var surface: android.view.Surface? = null
            try {
                val format = MediaFormat.createVideoFormat(attempt.mime, attempt.width, attempt.height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, attempt.bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, attempt.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, attempt.iFrameIntervalSec)
                    if (attempt.useVbr) {
                        setInteger(
                            MediaFormat.KEY_BITRATE_MODE,
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                        )
                    }
                    if (attempt.profile != null) {
                        setInteger(MediaFormat.KEY_PROFILE, attempt.profile)
                        resolveHighestSupportedLevel(attempt.codecName, attempt.mime, attempt.profile)?.let { level ->
                            setInteger(MediaFormat.KEY_LEVEL, level)
                        }
                    }
                    if (Build.VERSION.SDK_INT >= 29 && attempt.maxBFrames > 0) {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, attempt.maxBFrames)
                    }
                }
                val c = if (!attempt.codecName.isNullOrBlank()) {
                    MediaCodec.createByCodecName(attempt.codecName)
                } else {
                    MediaCodec.createEncoderByType(attempt.mime)
                }
                codec = c
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val s = c.createInputSurface()
                surface = s
                c.start()
                return ConfiguredEncoder(c, s, attempt)
            } catch (e: Exception) {
                lastError = e
                runCatching { surface?.release() }
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
            }
        }
        throw IOException("Could not configure hardware video encoder", lastError)
    }

    private fun publishToGallery(
        context: Context,
        stagedFile: File,
        baseName: String
    ): Pair<Uri?, String> {
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val displayName = "$baseName.mp4"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Folders.VIDEO_REL}/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values)
                ?: throw IOException("Could not create MediaStore entry")
            try {
                val pfd = resolver.openFileDescriptor(uri, "rw")
                    ?: throw IOException("Could not open MediaStore file descriptor")
                ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { sink ->
                    val copied = RecordingCopy.toFile(stagedFile, sink)
                    if (copied != stagedFile.length()) {
                        throw IOException("Incomplete MediaStore copy")
                    }
                }
                val doneValues = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                if (resolver.update(uri, doneValues, null, null) == 0) {
                    throw IOException("Could not finalize MediaStore video")
                }
                runCatching { resolver.notifyChange(uri, null, 0) }
                val actualName = runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
                    }
                }.getOrNull() ?: displayName
                return uri to actualName
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), Folders.APP)
            if (!dir.isDirectory && !dir.mkdirs()) {
                throw IOException("Could not create directory ${dir.absolutePath}")
            }
            var target = File(dir, "$baseName.mp4")
            var suffix = 1
            while (target.exists()) {
                target = File(dir, "$baseName-${suffix++}.mp4")
            }
            target.outputStream().use { sink ->
                val copied = RecordingCopy.toFile(stagedFile, sink)
                if (copied != stagedFile.length()) {
                    target.delete()
                    throw IOException("Incomplete file copy")
                }
            }
            val latch = CountDownLatch(1)
            var scannedUri: Uri? = null
            runCatching {
                MediaScannerConnection.scanFile(
                    context.applicationContext,
                    arrayOf(target.absolutePath),
                    arrayOf("video/mp4")
                ) { _, uri ->
                    scannedUri = uri
                    latch.countDown()
                }
                latch.await(2, TimeUnit.SECONDS)
            }
            return (scannedUri ?: Uri.fromFile(target)) to target.name
        }
    }
}
