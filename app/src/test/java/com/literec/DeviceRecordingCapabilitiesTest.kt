package com.literec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceRecordingCapabilitiesTest {

    @Test
    fun case1_1080p60HzPhoneDisables2kHighFpsAndExcessBitrates() {
        val encoder = DeviceRecordingCapabilities.EncoderSpec(
            maxBitrateBps = 40_000_000,
            widthAlignment = 16,
            heightAlignment = 16
        ) { w, h, fps ->
            w <= 2400 && h <= 1088 && fps <= 60
        }
        val caps = DeviceRecordingCapabilities(
            nativeWidth = 1080,
            nativeHeight = 2400,
            rawMaxRefreshRate = 59.94f,
            encoders = listOf(encoder)
        )

        // Resolution: 1080p & Native enabled, 2K (1440p) grayed out on 1080p screen
        assertEquals(listOf(true, false, true), caps.resolutionOptionStates())
        assertFalse(caps.isResolutionSupported(1440))
        assertTrue(caps.isResolutionSupported(1080))

        // FPS: only 60 FPS enabled (59.94Hz + 1Hz tolerance); 90..185 grayed out
        assertEquals(listOf(60), caps.enabledFrameRates(1080))
        assertEquals(listOf(true, false, false, false, false, false), caps.fpsOptionStates(1080))

        // Bitrate: 15, 25, 40 Mbps enabled; 60, 80, 100 Mbps grayed out
        assertEquals(listOf(15, 25, 40), caps.enabledBitratesMbps())
        assertEquals(listOf(true, true, true, false, false, false), caps.bitrateOptionStates())
    }

    @Test
    fun case2_2p8k144HzTabletEnables2kNative144FpsAnd60Mbps() {
        val encoder = DeviceRecordingCapabilities.EncoderSpec(
            maxBitrateBps = 60_000_000,
            widthAlignment = 2,
            heightAlignment = 2
        ) { w, h, fps ->
            w <= 3840 && h <= 2160 && fps <= 144
        }
        val caps = DeviceRecordingCapabilities(
            nativeWidth = 2880,
            nativeHeight = 1800,
            rawMaxRefreshRate = 143.9f,
            encoders = listOf(encoder)
        )

        // 1080p, 2K (1440p), and Native all enabled
        assertEquals(listOf(1080, 1440, 0), caps.enabledResolutions())
        assertEquals(listOf(true, true, true), caps.resolutionOptionStates())

        // 60, 90, 120, 144 FPS enabled; 165, 185 grayed out
        assertEquals(listOf(60, 90, 120, 144), caps.enabledFrameRates(1440))
        assertEquals(listOf(60, 90, 120, 144), caps.enabledFrameRates(0))
        assertEquals(listOf(true, true, true, true, false, false), caps.fpsOptionStates(0))

        // 15, 25, 40, 60 Mbps enabled; 80, 100 grayed out
        assertEquals(listOf(15, 25, 40, 60), caps.enabledBitratesMbps())
        assertEquals(listOf(true, true, true, true, false, false), caps.bitrateOptionStates())
    }

    @Test
    fun case3_185HzFlagshipSupportsFloatRefreshRateAlignmentAnd100Mbps() {
        // Vendor declares landscape-only limits (max 3840x2160) with 16x8 alignment and 100 Mbps
        val encoder = DeviceRecordingCapabilities.EncoderSpec(
            maxBitrateBps = 100_000_000,
            widthAlignment = 16,
            heightAlignment = 8
        ) { w, h, fps ->
            w % 16 == 0 && h % 8 == 0 && w <= 3840 && h <= 2160 && fps <= 240
        }
        val caps = DeviceRecordingCapabilities(
            nativeWidth = 1226,
            nativeHeight = 2714,
            rawMaxRefreshRate = 184.9f,
            encoders = listOf(encoder)
        )

        assertEquals(185, caps.displayRefreshRateRoundedHz)
        assertEquals(listOf(60, 90, 120, 144, 165, 185), caps.enabledFrameRates(1080))
        assertEquals(listOf(60, 90, 120, 144, 165, 185), caps.enabledFrameRates(0))
        assertEquals(listOf(15, 25, 40, 60, 80, 100), caps.enabledBitratesMbps())
        assertTrue(caps.fpsOptionStates(1080).all { it })
        assertTrue(caps.bitrateOptionStates().all { it })
    }

    @Test
    fun case4_switchingResolutionAutoDowngradesFpsAndHealsPersistedConfig() {
        // Encoder supports 1080p up to 185 FPS, 2K up to 144 FPS, and Native (1600x2560) up to 120 FPS
        val encoder = DeviceRecordingCapabilities.EncoderSpec(
            maxBitrateBps = 100_000_000,
            widthAlignment = 2,
            heightAlignment = 2
        ) { w, h, fps ->
            val pixelsPerSecond = w.toLong() * h * fps
            pixelsPerSecond <= 500_000_000L
        }
        val caps = DeviceRecordingCapabilities(
            nativeWidth = 1600,
            nativeHeight = 2560,
            rawMaxRefreshRate = 185f,
            encoders = listOf(encoder)
        )

        // At 1080p (1080x1728), 185 FPS = 345M px/s -> 185 FPS is enabled
        val at1080 = caps.resolvePresetSelection(requestedResolution = 1080, requestedFps = 185, requestedBitrateMbps = 100)
        assertEquals(DeviceRecordingCapabilities.PresetSelection(1080, 185, 100), at1080)

        // Switch from 1080p + 185 FPS to Native (1600x2560): 120 FPS = 491M px/s (ok), 144 FPS = 589M px/s (rejected)
        val atNative = caps.resolvePresetSelection(requestedResolution = 0, requestedFps = 185, requestedBitrateMbps = 100)
        assertEquals(DeviceRecordingCapabilities.PresetSelection(0, 120, 100), atNative)

        // Persisted unsupported config on a 1080p 60Hz 20Mbps device heals to 1080p + 60 FPS + 15 Mbps
        val budgetCaps = DeviceRecordingCapabilities(
            nativeWidth = 1080,
            nativeHeight = 1920,
            rawMaxRefreshRate = 60f,
            encoders = listOf(
                DeviceRecordingCapabilities.EncoderSpec(maxBitrateBps = 20_000_000) { w, h, fps ->
                    w <= 1920 && h <= 1080 && fps <= 60
                }
            )
        )
        val healed = budgetCaps.resolvePresetSelection(requestedResolution = 1440, requestedFps = 185, requestedBitrateMbps = 25)
        assertEquals(DeviceRecordingCapabilities.PresetSelection(1080, 60, 15), healed)
    }

    @Test
    fun case5_probeEmptyOrThrowingEncoderFallsBackSafelyToBaseline() {
        val emptyCaps = DeviceRecordingCapabilities(
            nativeWidth = 1440,
            nativeHeight = 3200,
            rawMaxRefreshRate = Float.NaN,
            encoders = emptyList()
        )
        assertEquals(listOf(1080), emptyCaps.enabledResolutions())
        assertEquals(listOf(60), emptyCaps.enabledFrameRates(1080))
        assertEquals(listOf(15), emptyCaps.enabledBitratesMbps())
        assertEquals(
            DeviceRecordingCapabilities.PresetSelection(1080, 60, 15),
            emptyCaps.resolvePresetSelection(1440, 185, 100)
        )

        val throwingEncoder = DeviceRecordingCapabilities.EncoderSpec(
            maxBitrateBps = -1,
            widthAlignment = 0,
            heightAlignment = -8
        ) { _, _, _ ->
            throw IllegalStateException("corrupt vendor media_codecs.xml")
        }
        val throwingCaps = DeviceRecordingCapabilities(
            nativeWidth = 1080,
            nativeHeight = 2400,
            rawMaxRefreshRate = 0f,
            encoders = listOf(throwingEncoder)
        )
        assertEquals(listOf(1080), throwingCaps.enabledResolutions())
        assertEquals(listOf(60), throwingCaps.enabledFrameRates(1080))
        assertEquals(listOf(15), throwingCaps.enabledBitratesMbps())
        assertEquals(
            DeviceRecordingCapabilities.PresetSelection(1080, 60, 15),
            throwingCaps.resolvePresetSelection(0, 165, 80)
        )
    }

    @Test
    fun softwareCodecFilterExcludesGoogleAndAndroidSoftwareNames() {
        assertTrue(DeviceRecordingCapabilities.isSoftwareCodecName("OMX.google.h264.encoder"))
        assertTrue(DeviceRecordingCapabilities.isSoftwareCodecName("c2.android.avc.encoder"))
        assertTrue(DeviceRecordingCapabilities.isSoftwareCodecName("OMX.ffmpeg.h264.encoder"))
        assertFalse(DeviceRecordingCapabilities.isSoftwareCodecName("c2.qti.avc.encoder"))
        assertFalse(DeviceRecordingCapabilities.isSoftwareCodecName("OMX.MTK.VIDEO.ENCODER.AVC"))
    }
}
