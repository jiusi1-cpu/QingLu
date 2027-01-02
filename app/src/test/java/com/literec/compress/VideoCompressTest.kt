package com.literec.compress

import android.media.MediaCodecInfo
import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoCompressTest {

    private fun sampleHevcCap(
        maxW: Int = 3840,
        maxH: Int = 2160,
        maxFps: Int = 185
    ) = EncoderCapSpec(
        mime = VideoCompressPlanner.MIME_HEVC,
        codecName = "c2.qti.hevc.encoder",
        maxWidth = maxW,
        maxHeight = maxH,
        widthAlignment = 2,
        heightAlignment = 2,
        minBitrateBps = 300_000,
        maxBitrateBps = 100_000_000,
        supportsVbr = true,
        supportedProfiles = setOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain),
        maxSupportedFps = maxFps
    )

    private fun sampleAvcCap(
        maxW: Int = 3840,
        maxH: Int = 2160,
        alignW: Int = 16,
        alignH: Int = 16,
        maxFps: Int = 185
    ) = EncoderCapSpec(
        mime = VideoCompressPlanner.MIME_AVC,
        codecName = "c2.qti.avc.encoder",
        maxWidth = maxW,
        maxHeight = maxH,
        widthAlignment = alignW,
        heightAlignment = alignH,
        minBitrateBps = 300_000,
        maxBitrateBps = 100_000_000,
        supportsVbr = true,
        supportedProfiles = setOf(
            MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        ),
        maxSupportedFps = maxFps
    )

    @Test
    fun `duration limit allows 30m00s and blocks 30m01s plus enforces free storage`() {
        val baseMeta = SourceVideoMeta(
            displayName = "PUBG_Match.mp4",
            sizeBytes = 1_000L * 1024L * 1024L, // 1000 MB
            durationMs = 1_800_000L, // Exactly 30:00
            encodedWidth = 1080,
            encodedHeight = 2400,
            rotationDegrees = 0,
            frameRate = 120f,
            videoMime = VideoCompressPlanner.MIME_AVC,
            audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
            estimatedVideoBitrateBps = 60_000_000L
        )

        val plentyStorage = 3_000L * 1024L * 1024L
        assertTrue(VideoCompressPlanner.isDurationAllowed(1_800_000L))
        assertEquals(
            CompressValidationResult.VALID,
            VideoCompressPlanner.validateSource(baseMeta, plentyStorage)
        )

        val overLimitMeta = baseMeta.copy(durationMs = 1_800_001L) // 30:00.001
        assertFalse(VideoCompressPlanner.isDurationAllowed(1_800_001L))
        assertEquals(
            CompressValidationResult.DURATION_OVER_LIMIT,
            VideoCompressPlanner.validateSource(overLimitMeta, plentyStorage)
        )

        // 1000 MB source requires >= 1200 MB free space (1.2x)
        val tightStorage = 1_100L * 1024L * 1024L
        assertEquals(
            CompressValidationResult.INSUFFICIENT_STORAGE,
            VideoCompressPlanner.validateSource(baseMeta, tightStorage)
        )

        // Small 50 MB source still requires >= 500 MB floor
        val smallMeta = baseMeta.copy(sizeBytes = 50L * 1024L * 1024L)
        assertEquals(
            CompressValidationResult.INSUFFICIENT_STORAGE,
            VideoCompressPlanner.validateSource(smallMeta, 450L * 1024L * 1024L)
        )
        assertEquals(
            CompressValidationResult.VALID,
            VideoCompressPlanner.validateSource(smallMeta, 520L * 1024L * 1024L)
        )
    }

    @Test
    fun `platform HD preset downscales 2K 120fps to 1080p 60fps HEVC without upscaling 720p 30fps`() {
        val hevc = sampleHevcCap()
        val avc = sampleAvcCap()

        val source2k120 = SourceVideoMeta(
            displayName = "Game_2K_120.mp4",
            sizeBytes = 1_500_000_000L,
            durationMs = 120_000L,
            encodedWidth = 1440,
            encodedHeight = 3168,
            rotationDegrees = 0,
            frameRate = 120f,
            videoMime = VideoCompressPlanner.MIME_AVC,
            audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
            estimatedVideoBitrateBps = 80_000_000L
        )
        val plan2k = VideoCompressPlanner.plan(
            source = source2k120,
            preset = CompressPreset.PLATFORM_HD,
            hevcCap = hevc,
            avcCap = avc,
            windows = emptyList(),
            sdkInt = 35
        )
        assertEquals(VideoCompressPlanner.MIME_HEVC, plan2k.selectedMime)
        assertFalse(plan2k.fellBackToAvc)
        assertEquals(1080, plan2k.targetEncodedWidth)
        assertEquals(2376, plan2k.targetEncodedHeight)
        assertEquals(60, plan2k.targetFps)
        assertTrue(plan2k.shouldDecimateFps)

        // 720p 30 FPS source on Preset 2 MUST remain 720p 30 FPS (no upscale, no frame interpolation)
        val source720p30 = SourceVideoMeta(
            displayName = "Clip_720p_30.mp4",
            sizeBytes = 90_000_000L,
            durationMs = 60_000L,
            encodedWidth = 720,
            encodedHeight = 1280,
            rotationDegrees = 0,
            frameRate = 30f,
            videoMime = VideoCompressPlanner.MIME_AVC,
            audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
            estimatedVideoBitrateBps = 12_000_000L
        )
        val plan720 = VideoCompressPlanner.plan(
            source = source720p30,
            preset = CompressPreset.PLATFORM_HD,
            hevcCap = hevc,
            avcCap = avc,
            windows = emptyList(),
            sdkInt = 35
        )
        assertEquals(720, plan720.targetEncodedWidth)
        assertEquals(1280, plan720.targetEncodedHeight)
        assertEquals(30, plan720.targetFps)
        assertFalse(plan720.shouldDecimateFps)
    }

    @Test
    fun `missing hardware HEVC falls back cleanly to H264 High and preset 3 explicitly selects H264`() {
        val avcOnly = sampleAvcCap(alignW = 16, alignH = 16)
        val source = SourceVideoMeta(
            displayName = "Rec_1080_90.mp4",
            sizeBytes = 450_000_000L,
            durationMs = 60_000L,
            encodedWidth = 1080,
            encodedHeight = 2400,
            rotationDegrees = 0,
            frameRate = 90f,
            videoMime = VideoCompressPlanner.MIME_AVC,
            audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
            estimatedVideoBitrateBps = 60_000_000L
        )

        val fallbackPlan = VideoCompressPlanner.plan(
            source = source,
            preset = CompressPreset.VISUALLY_LOSSLESS,
            hevcCap = null,
            avcCap = avcOnly,
            windows = emptyList(),
            sdkInt = 34
        )
        assertEquals(VideoCompressPlanner.MIME_AVC, fallbackPlan.selectedMime)
        assertTrue(fallbackPlan.fellBackToAvc)
        assertEquals(0, fallbackPlan.targetEncodedWidth % 16)
        assertEquals(0, fallbackPlan.targetEncodedHeight % 16)
        assertEquals(90, fallbackPlan.targetFps)
        assertEquals(
            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
            fallbackPlan.encoderAttempts.first().profile
        )

        val preset3Plan = VideoCompressPlanner.plan(
            source = source,
            preset = CompressPreset.FAST_COMPAT_AVC,
            hevcCap = sampleHevcCap(),
            avcCap = avcOnly,
            windows = emptyList(),
            sdkInt = 34
        )
        assertEquals(VideoCompressPlanner.MIME_AVC, preset3Plan.selectedMime)
        assertFalse(preset3Plan.fellBackToAvc)
    }

    @Test
    fun `per-scene zero-decode scan assigns higher bitrate to firefight than calm scenes and stays below source bitrate`() {
        val fps = 60
        val frameDurationUs = 1_000_000L / fps
        val acc = VideoCompressPlanner.WindowAccumulator()

        // 30 seconds total:
        // 0s..10s: calm static lobby (~20 Mbps -> ~41,666 bytes/frame)
        // 10s..20s: intense firefight (~80 Mbps -> ~166,666 bytes/frame)
        // 20s..30s: calm static inventory (~20 Mbps -> ~41,666 bytes/frame)
        val totalFrames = 30 * fps
        for (frame in 0 until totalFrames) {
            val ptsUs = frame * frameDurationUs
            val sec = ptsUs / 1_000_000L
            val frameBytes = if (sec in 10L..19L) 166_666 else 41_666
            acc.addSample(ptsUs, frameBytes)
        }

        val windows = acc.build(30_000_000L)
        assertEquals(15, windows.size)

        val measuredSourceBps = (acc.totalBytes * 8_000_000L) / 30_000_000L // ~40 Mbps average
        val schedule = VideoCompressPlanner.buildSceneBitrateSchedule(
            preset = CompressPreset.VISUALLY_LOSSLESS,
            mime = VideoCompressPlanner.MIME_HEVC,
            targetWidth = 1080,
            targetHeight = 2400,
            targetFps = 60,
            sourceVideoBitrateBps = measuredSourceBps,
            encoderCap = sampleHevcCap(),
            windows = windows
        )

        val calmEarlyBps = schedule.targetBitrateAt(4_000_000L)
        val firefightMidBps = schedule.targetBitrateAt(14_000_000L)
        val calmLateBps = schedule.targetBitrateAt(24_000_000L)

        assertTrue(
            "Expected firefight bitrate ($firefightMidBps) > calm bitrate ($calmEarlyBps)",
            firefightMidBps > calmEarlyBps
        )
        assertTrue(
            "Expected firefight bitrate ($firefightMidBps) > late calm bitrate ($calmLateBps)",
            firefightMidBps > calmLateBps
        )
        assertTrue(
            "Expected weighted average bitrate (${schedule.averageTargetBitrateBps}) < source ($measuredSourceBps)",
            schedule.averageTargetBitrateBps < measuredSourceBps
        )

        // Anti-inflation summary check when output happens to be >= ultra-low-bitrate source
        val inflated = VideoCompressPlanner.summarizeSizeComparison(10_000_000L, 10_500_000L)
        assertFalse(inflated.didShrink)
        assertEquals(0, inflated.savedPercent)

        val shrunk = VideoCompressPlanner.summarizeSizeComparison(1_000_000_000L, 350_000_000L)
        assertTrue(shrunk.didShrink)
        assertEquals(65, shrunk.savedPercent)
    }

    @Test
    fun `frame decimator reduces 120fps to 60fps by half with strictly monotonic timestamps under jitter`() {
        val decimator = VideoCompressPlanner.FrameRateDecimator(sourceFps = 120f, targetFps = 60)
        val keptPts = ArrayList<Long>()
        val baseStepUs = 8_333L // ~120 FPS

        // Simulate 2 seconds (240 frames) with realistic VFR jitter (-30us / +30us alternating)
        for (i in 0 until 240) {
            val jitter = if (i % 2 == 0) -30L else 30L
            val ptsUs = (i * baseStepUs + jitter).coerceAtLeast(0L)
            if (decimator.shouldKeep(ptsUs)) {
                keptPts.add(ptsUs)
            }
        }

        // 240 input frames @ 120fps -> ~120 output frames @ 60fps
        assertTrue("Expected ~120 kept frames, got ${keptPts.size}", keptPts.size in 118..122)
        for (i in 1 until keptPts.size) {
            assertTrue(
                "Timestamps must strictly increase: ${keptPts[i - 1]} -> ${keptPts[i]}",
                keptPts[i] > keptPts[i - 1]
            )
        }
    }

    @Test
    fun `encoder fallback ladder omits B-frames below API 29 and degrades gracefully on API 29 plus`() {
        val hevc = sampleHevcCap()
        val avc = sampleAvcCap()
        val source = SourceVideoMeta(
            displayName = "Clip.mp4",
            sizeBytes = 300_000_000L,
            durationMs = 30_000L,
            encodedWidth = 1080,
            encodedHeight = 2400,
            rotationDegrees = 90,
            frameRate = 60f,
            videoMime = VideoCompressPlanner.MIME_AVC,
            audioMime = MediaFormat.MIMETYPE_AUDIO_AAC,
            estimatedVideoBitrateBps = 50_000_000L
        )

        // API 28 (Android 9): must NEVER configure maxBFrames > 0
        val api28Plan = VideoCompressPlanner.plan(
            source = source,
            preset = CompressPreset.VISUALLY_LOSSLESS,
            hevcCap = hevc,
            avcCap = avc,
            windows = emptyList(),
            sdkInt = 28
        )
        assertTrue(api28Plan.encoderAttempts.all { it.maxBFrames == 0 })

        // API 34 (Android 14): first attempt has High/Main Profile + B-frames, followed by 0 B-frames, default profile, and H.264 fallback
        val api34Plan = VideoCompressPlanner.plan(
            source = source,
            preset = CompressPreset.VISUALLY_LOSSLESS,
            hevcCap = hevc,
            avcCap = avc,
            windows = emptyList(),
            sdkInt = 34
        )
        val attempts = api34Plan.encoderAttempts
        assertTrue(attempts.size >= 4)
        assertEquals(VideoCompressPlanner.MIME_HEVC, attempts[0].mime)
        assertEquals(1, attempts[0].maxBFrames)
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain, attempts[0].profile)

        assertEquals(VideoCompressPlanner.MIME_HEVC, attempts[1].mime)
        assertEquals(0, attempts[1].maxBFrames)
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain, attempts[1].profile)

        assertEquals(VideoCompressPlanner.MIME_HEVC, attempts[2].mime)
        assertEquals(0, attempts[2].maxBFrames)
        assertEquals(null, attempts[2].profile)

        assertTrue("Fallback ladder must include H.264 safety fallback", attempts.any { it.mime == VideoCompressPlanner.MIME_AVC })

        // B-frame PTS normalizer preserves out-of-order B-frame PTS while non-B-frame normalizer forces monotonic
        val bFrameNorm = VideoCompressPlanner.MuxerPtsNormalizer(hasBFrames = true)
        assertEquals(0L, bFrameNorm.normalize(0L))
        assertEquals(33_333L, bFrameNorm.normalize(33_333L))
        assertEquals(16_666L, bFrameNorm.normalize(16_666L))

        val noBFrameNorm = VideoCompressPlanner.MuxerPtsNormalizer(hasBFrames = false)
        assertEquals(0L, noBFrameNorm.normalize(0L))
        assertEquals(33_333L, noBFrameNorm.normalize(33_333L))
        assertEquals(33_334L, noBFrameNorm.normalize(16_666L))

        assertEquals("Clip_QingLu_瘦身", VideoCompressPlanner.buildExportBaseName("Clip.mp4", "瘦身"))
    }
}
