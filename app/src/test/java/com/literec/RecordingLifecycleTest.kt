package com.literec

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RecordingLifecycleTest {
    @Test fun currentStartIsClaimedOnceAndCancelledStartIgnoresLateSample() {
        val cancelled = RecorderService.CaptureStart(null)
        assertFalse(cancelled.claimRecording())
        cancelled.wake.countDown()
        cancelled.firstPrimarySample = true
        assertFalse(cancelled.claimRecording())

        val current = RecorderService.CaptureStart(null)
        assertFalse(current.claimRecording())
        current.firstPrimarySample = true
        assertTrue(current.claimRecording())
        assertFalse(current.claimRecording())
    }

    @Test fun stopTapRequiresSecondTapWithinItsCurrentWindow() {
        val gesture = RecordingStopGesture()
        assertFalse(gesture.tap(100L))
        assertTrue(gesture.tap(101L))
        assertFalse(gesture.tap(102L))
        gesture.disarm()
        assertFalse(gesture.tap(103L))
        assertFalse(gesture.tap(103L + RecordingStopGesture.WAKE_MS))
        assertTrue(gesture.isArmed(104L + RecordingStopGesture.WAKE_MS))
    }

    @Test fun onlyCompletedVideoWriteSignalsARecordingWithBothTracks() {
        val native = Mockito.mock(MediaMuxer::class.java)
        Mockito.`when`(native.addTrack(Mockito.any(MediaFormat::class.java))).thenReturn(0, 1)
        val videoWriteStarted = CountDownLatch(1)
        val allowVideoWrite = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val readyCount = AtomicInteger()
        Mockito.doAnswer { invocation ->
            if (invocation.getArgument<Int>(0) == 0) {
                videoWriteStarted.countDown()
                check(allowVideoWrite.await(5L, TimeUnit.SECONDS))
            }
            null
        }.`when`(native).writeSampleData(Mockito.anyInt(), Mockito.any(ByteBuffer::class.java),
            Mockito.any(MediaCodec.BufferInfo::class.java))
        val muxer = SafeMuxer({ native }, videoRequired = true, audioRequested = true, onAudioOmitted = {},
            onFirstPrimarySample = { readyCount.incrementAndGet(); ready.countDown() }, onFailure = {})
        muxer.startClock()
        try {
            muxer.addTrack(true, MediaFormat())
            muxer.addTrack(false, MediaFormat())
            muxer.write(false, data(), info(1L))
            assertTrue(muxer.write(true, data(), info(2L)))
            assertEquals(0, readyCount.get())
            muxer.write(true, data(), info(3L, MediaCodec.BUFFER_FLAG_KEY_FRAME))
            assertTrue(videoWriteStarted.await(5L, TimeUnit.SECONDS))
            assertEquals(0, readyCount.get())
            allowVideoWrite.countDown()
            assertTrue(ready.await(5L, TimeUnit.SECONDS))
            muxer.write(true, data(), info(4L))
        } finally {
            allowVideoWrite.countDown()
            muxer.finish()
        }
        assertEquals(1, readyCount.get())
        Mockito.verify(native).stop()
        Mockito.verify(native).release()
    }

    @Test fun failedPrimaryWriteNeverSignalsAndAudioOnlyUsesAudioPrimary() {
        val native = Mockito.mock(MediaMuxer::class.java)
        Mockito.doThrow(IllegalStateException("disk failed")).doNothing().`when`(native)
            .writeSampleData(Mockito.anyInt(), Mockito.any(ByteBuffer::class.java),
                Mockito.any(MediaCodec.BufferInfo::class.java))
        val failed = CountDownLatch(1)
        val readyCount = AtomicInteger()
        fun audioMuxer() = SafeMuxer({ native }, videoRequired = false, audioRequested = true, onAudioOmitted = {},
            onFirstPrimarySample = { readyCount.incrementAndGet() }, onFailure = { failed.countDown() })

        val rejected = audioMuxer()
        rejected.startClock()
        rejected.addTrack(false, MediaFormat())
        rejected.write(false, data(), info(1L))
        assertTrue(failed.await(5L, TimeUnit.SECONDS))
        assertFalse(rejected.finish())
        assertEquals(0, readyCount.get())

        val accepted = audioMuxer()
        accepted.startClock()
        accepted.addTrack(false, MediaFormat())
        accepted.write(false, data(), info(1L))
        assertTrue(accepted.finish())
        assertEquals(1, readyCount.get())
    }

    private fun data(): ByteBuffer = ByteBuffer.allocateDirect(4).apply { putInt(0, 42) }

    private fun info(ptsUs: Long, sampleFlags: Int = 0) = MediaCodec.BufferInfo().apply {
        size = 4
        presentationTimeUs = ptsUs
        flags = sampleFlags
    }
}
