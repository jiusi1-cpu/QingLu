package com.literec

import android.content.pm.ServiceInfo
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class CoreRecordingPolishTest {

    @Test
    fun pauseResumeTimelineYields25sAlignedStrictMonotonicVideoAndAudio() {
        // Sequence: Record 10s -> Pause 30s -> Resume 10s -> Pause 15s -> Resume 5s = 25s active
        val timeline = RecordingTimeline()
        val startUs = 1_000_000L
        timeline.start(startUs)

        val videoPtsList = ArrayList<Long>()
        val audioPtsList = ArrayList<Long>()
        val frameStepUs = 16_667L // ~60 FPS
        val audioFrames = 1024
        val sampleRate = 48_000
        val audioStepUs = audioFrames * 1_000_000L / sampleRate // 21,333 us

        fun feedActiveInterval(beginUs: Long, durationUs: Long, firstFrameNeedsKey: Boolean) {
            var vClock = beginUs
            var firstVideo = true
            while (vClock < beginUs + durationUs) {
                if (firstVideo && firstFrameNeedsKey) {
                    // Stale non-keyframe right after resume must be dropped
                    assertEquals(RecordingTimeline.DROP_PTS, timeline.mapVideoPts(vClock, vClock, isKeyFrame = false))
                }
                val isKey = firstVideo || ((vClock - beginUs) % 1_000_000L < frameStepUs)
                val pts = timeline.mapVideoPts(vClock, vClock, isKey)
                assertTrue("Expected non-negative video PTS, got $pts", pts >= 0L)
                videoPtsList.add(pts)
                firstVideo = false
                vClock += frameStepUs
            }

            var aClockEnd = beginUs + audioStepUs
            while (aClockEnd <= beginUs + durationUs) {
                val pts = timeline.mapAudioPts(aClockEnd, audioFrames, sampleRate)
                assertTrue("Expected non-negative audio PTS, got $pts", pts >= 0L)
                audioPtsList.add(pts)
                aClockEnd += audioStepUs
            }
        }

        // 1) Record 10s: [1s .. 11s]
        feedActiveInterval(startUs, 10_000_000L, firstFrameNeedsKey = true)

        // 2) Pause 30s: [11s .. 41s]
        val pause1At = startUs + 10_000_000L
        assertTrue(timeline.pause(pause1At))
        assertFalse(timeline.pause(pause1At + 100L))
        assertEquals(10_000_000L, timeline.elapsedActiveUs(pause1At + 15_000_000L))
        assertEquals(RecordingTimeline.DROP_PTS, timeline.mapVideoPts(pause1At + 50_000L, pause1At + 50_000L, true))
        assertEquals(RecordingTimeline.DROP_PTS, timeline.mapAudioPts(pause1At + 50_000L, audioFrames, sampleRate))

        // 3) Resume and record 10s: [41s .. 51s]
        val resume1At = pause1At + 30_000_000L
        assertTrue(timeline.resume(resume1At))
        // Pre-resume late buffer must be dropped
        assertEquals(RecordingTimeline.DROP_PTS, timeline.mapVideoPts(resume1At - 1_000L, resume1At, true))
        feedActiveInterval(resume1At, 10_000_000L, firstFrameNeedsKey = true)

        // 4) Pause 15s: [51s .. 66s]
        val pause2At = resume1At + 10_000_000L
        assertTrue(timeline.pause(pause2At))
        assertEquals(20_000_000L, timeline.elapsedActiveUs(pause2At + 9_000_000L))
        assertEquals(RecordingTimeline.DROP_PTS, timeline.mapAudioPts(pause2At + 30_000L, audioFrames, sampleRate))

        // 5) Resume and record 5s: [66s .. 71s]
        val resume2At = pause2At + 15_000_000L
        assertTrue(timeline.resume(resume2At))
        feedActiveInterval(resume2At, 5_000_000L, firstFrameNeedsKey = true)

        val endUs = resume2At + 5_000_000L
        assertEquals(45_000_000L, timeline.accumulatedPausedUs)
        assertEquals(25_000_000L, timeline.elapsedActiveUs(endUs))

        // Strict monotonicity and zero negative values on both tracks
        for (i in 1 until videoPtsList.size) {
            assertTrue("Video PTS not strictly increasing at $i", videoPtsList[i] > videoPtsList[i - 1])
        }
        for (i in 1 until audioPtsList.size) {
            assertTrue("Audio PTS not strictly increasing at $i", audioPtsList[i] > audioPtsList[i - 1])
        }

        // Total effective span of both tracks is ~25s and aligned within one frame
        val videoDurationUs = videoPtsList.last() + frameStepUs
        val audioDurationUs = audioPtsList.last() + audioStepUs
        assertTrue("Video active duration $videoDurationUs should be ~25s", abs(videoDurationUs - 25_000_000L) <= frameStepUs * 2)
        assertTrue("Audio active duration $audioDurationUs should be ~25s", abs(audioDurationUs - 25_000_000L) <= audioStepUs * 2)
        assertTrue("A/V end timestamps must stay aligned", abs(videoDurationUs - audioDurationUs) <= 30_000L)
    }

    @Test
    fun longRecordingAudioDriftReanchorsWithoutBackwardJump() {
        val timeline = RecordingTimeline()
        timeline.start(0L)
        val firstV = timeline.mapVideoPts(0L, 0L, isKeyFrame = true)
        assertEquals(0L, firstV)

        val stepUs = 20_000L // 960 frames @ 48 kHz
        val pts0 = timeline.mapAudioPts(20_000L, 960, 48_000)
        assertEquals(0L, pts0)

        // Simulate AudioRecord buffer overrun jumping wall clock forward by +120ms (> 45ms threshold)
        val ptsAfterLag = timeline.mapAudioPts(160_000L, 960, 48_000)
        assertEquals(140_000L, ptsAfterLag)

        // Simulate clock slightly behind expected next PTS: must still strictly increase (> lastAudioPtsUs)
        val ptsMonotonicGuard = timeline.mapAudioPts(100_000L, 960, 48_000)
        assertTrue(ptsMonotonicGuard > ptsAfterLag)
        assertTrue(stepUs > 0L)
    }

    @Test
    fun autoSplitPolicyVerifies3p5Gb15Min30MinOffAndExcludesPausedTime() {
        // 15 Mbps short recording (60s ~= 112.5 MB) does not trigger default 3.5 GB split
        val short15MbpsBytes = 112L * 1024L * 1024L
        assertFalse(
            SegmentSplitPolicy.shouldRequestSplit(
                SegmentSplitPolicy.MODE_SIZE_3_5_GB,
                currentSegmentBytes = short15MbpsBytes,
                currentSegmentActiveDurationUs = 60_000_000L
            )
        )
        // High bitrate reaching 3.5 GB triggers pendingSplit
        assertTrue(
            SegmentSplitPolicy.shouldRequestSplit(
                SegmentSplitPolicy.MODE_SIZE_3_5_GB,
                currentSegmentBytes = SegmentSplitPolicy.BYTES_3_5_GB,
                currentSegmentActiveDurationUs = 300_000_000L
            )
        )

        // Duration modes exclude paused duration because timeline active PTS subtracts totalPausedUs
        val timeline = RecordingTimeline()
        timeline.start(0L)
        timeline.mapVideoPts(0L, 0L, isKeyFrame = true)
        // 10 min active -> 25 min paused -> 4 min active = 14 min active (< 15 min)
        timeline.pause(600_000_000L)
        timeline.resume(2_100_000_000L)
        val activeAt14Min = timeline.mapVideoPts(2_340_000_000L, 2_340_000_000L, isKeyFrame = true)
        assertEquals(14L * 60L * 1_000_000L, activeAt14Min)
        assertFalse(
            SegmentSplitPolicy.shouldRequestSplit(
                SegmentSplitPolicy.MODE_DURATION_15_MIN,
                currentSegmentBytes = 500_000_000L,
                currentSegmentActiveDurationUs = activeAt14Min
            )
        )

        // +1 min active -> 15 min active triggers 15-min split, still below 30-min split, and OFF never splits
        val activeAt15Min = timeline.mapVideoPts(2_400_000_000L, 2_400_000_000L, isKeyFrame = false)
        assertEquals(15L * 60L * 1_000_000L, activeAt15Min)
        assertTrue(
            SegmentSplitPolicy.shouldRequestSplit(
                SegmentSplitPolicy.MODE_DURATION_15_MIN,
                currentSegmentBytes = 500_000_000L,
                currentSegmentActiveDurationUs = activeAt15Min
            )
        )
        assertFalse(
            SegmentSplitPolicy.shouldRequestSplit(
                SegmentSplitPolicy.MODE_DURATION_30_MIN,
                currentSegmentBytes = 500_000_000L,
                currentSegmentActiveDurationUs = activeAt15Min
            )
        )
        assertTrue(
            SegmentSplitPolicy.shouldRequestSplit(
                SegmentSplitPolicy.MODE_DURATION_30_MIN,
                currentSegmentBytes = 900_000_000L,
                currentSegmentActiveDurationUs = SegmentSplitPolicy.DURATION_30_MIN_US
            )
        )
        assertFalse(
            SegmentSplitPolicy.shouldRequestSplit(
                SegmentSplitPolicy.MODE_OFF,
                currentSegmentBytes = SegmentSplitPolicy.BYTES_3_5_GB * 2,
                currentSegmentActiveDurationUs = SegmentSplitPolicy.DURATION_30_MIN_US * 2
            )
        )

        // Commit split waits strictly for a video keyframe
        assertFalse(SegmentSplitPolicy.shouldCommitSplitAtSample(pendingSplit = true, videoRequired = true, isVideoTrack = false, isKeyFrame = true))
        assertFalse(SegmentSplitPolicy.shouldCommitSplitAtSample(pendingSplit = true, videoRequired = true, isVideoTrack = true, isKeyFrame = false))
        assertTrue(SegmentSplitPolicy.shouldCommitSplitAtSample(pendingSplit = true, videoRequired = true, isVideoTrack = true, isKeyFrame = true))

        assertEquals("REC_20270101_160000", SegmentSplitPolicy.segmentBaseName("REC_20270101_160000", 1))
        assertEquals("REC_20270101_160000_part2", SegmentSplitPolicy.segmentBaseName("REC_20270101_160000", 2))
        assertEquals("REC_20270101_160000_part3", SegmentSplitPolicy.segmentBaseName("REC_20270101_160000", 3))
    }

    @Test
    fun safeMuxerRotatesToPart2OnNextKeyframeAndRebasesPtsToZero() {
        val muxer1 = Mockito.mock(MediaMuxer::class.java)
        val muxer2 = Mockito.mock(MediaMuxer::class.java)
        Mockito.`when`(muxer1.addTrack(Mockito.any(MediaFormat::class.java))).thenReturn(0)
        Mockito.`when`(muxer2.addTrack(Mockito.any(MediaFormat::class.java))).thenReturn(0)

        val muxer2FirstPts = ArrayList<Long>()
        val muxer2KeyWritten = CountDownLatch(1)
        Mockito.doAnswer { inv ->
            val info = inv.getArgument<MediaCodec.BufferInfo>(2)
            muxer2FirstPts.add(info.presentationTimeUs)
            muxer2KeyWritten.countDown()
            null
        }.`when`(muxer2).writeSampleData(Mockito.anyInt(), Mockito.any(ByteBuffer::class.java), Mockito.any(MediaCodec.BufferInfo::class.java))

        val syncRequested = AtomicBoolean(false)
        val rotated = CountDownLatch(1)
        val safeMuxer = SafeMuxer(
            newMuxer = { muxer1 },
            videoRequired = true,
            audioRequested = false,
            onAudioOmitted = {},
            splitMode = SegmentSplitPolicy.MODE_DURATION_15_MIN,
            nextSegmentMuxer = {
                rotated.countDown()
                muxer2
            },
            onRequestVideoSync = { syncRequested.set(true) },
            onFailure = {}
        )
        safeMuxer.startClock()
        safeMuxer.addTrack(true, MediaFormat())

        val payload = ByteBuffer.allocateDirect(8).apply { putLong(0, 99L) }
        fun info(ptsUs: Long, flags: Int = 0) = MediaCodec.BufferInfo().apply {
            size = 8
            presentationTimeUs = ptsUs
            this.flags = flags
        }

        // Write segment 1 keyframe at 0s, then reach 15 min on a P-frame (triggers pendingSplit)
        safeMuxer.write(true, payload, info(0L, MediaCodec.BUFFER_FLAG_KEY_FRAME))
        safeMuxer.write(true, payload, info(SegmentSplitPolicy.DURATION_15_MIN_US, 0))
        // Non-keyframe after threshold still goes to muxer1; next keyframe rotates to muxer2 at PTS=0
        Thread.sleep(40L)
        assertTrue(syncRequested.get())
        safeMuxer.write(true, payload, info(SegmentSplitPolicy.DURATION_15_MIN_US + 16_667L, 0))
        safeMuxer.write(true, payload, info(SegmentSplitPolicy.DURATION_15_MIN_US + 33_333L, MediaCodec.BUFFER_FLAG_KEY_FRAME))

        assertTrue(rotated.await(5L, TimeUnit.SECONDS))
        assertTrue(muxer2KeyWritten.await(5L, TimeUnit.SECONDS))
        assertTrue(safeMuxer.finish())

        Mockito.verify(muxer1).stop()
        Mockito.verify(muxer1).release()
        Mockito.verify(muxer2).stop()
        Mockito.verify(muxer2).release()
        assertEquals(0L, muxer2FirstPts.first())
    }

    @Test
    fun lowStorageGuardTriggersBelow500MbAndPollsEvery50Mb() {
        val mb = 1024L * 1024L
        assertTrue(StorageGuardPolicy.isLowStorage(499L * mb))
        assertTrue(StorageGuardPolicy.isLowStorage(0L))
        assertFalse(StorageGuardPolicy.isLowStorage(500L * mb))
        assertFalse(StorageGuardPolicy.isLowStorage(2_048L * mb))
        assertFalse(StorageGuardPolicy.isLowStorage(-1L))

        assertFalse(StorageGuardPolicy.shouldPollAfterWrite(0L, 49L * mb))
        assertTrue(StorageGuardPolicy.shouldPollAfterWrite(0L, 50L * mb))
    }

    @Test
    fun dndSessionControllerPreservesDuringPauseAndRestoresOnNormalAndAbnormalExit() {
        class FakeDndGateway(
            var granted: Boolean,
            var currentFilter: Int
        ) : DndSessionController.Gateway {
            val history = ArrayList<Int>()
            override fun isPolicyAccessGranted(): Boolean = granted
            override fun getCurrentInterruptionFilter(): Int = currentFilter
            override fun setInterruptionFilter(filter: Int) {
                currentFilter = filter
                history.add(filter)
            }
        }

        // 1) Opt-out or unauthorized: never touches system interruption filter
        val disabledGateway = FakeDndGateway(granted = true, currentFilter = DndSessionController.FILTER_ALL)
        val disabledCtrl = DndSessionController(disabledGateway)
        assertFalse(disabledCtrl.onRecordingStart(autoDndEnabled = false))
        assertTrue(disabledGateway.history.isEmpty())

        val ungrantedGateway = FakeDndGateway(granted = false, currentFilter = DndSessionController.FILTER_ALL)
        val ungrantedCtrl = DndSessionController(ungrantedGateway)
        assertFalse(ungrantedCtrl.onRecordingStart(autoDndEnabled = true))
        assertTrue(ungrantedGateway.history.isEmpty())

        // 2) Enabled + granted: saves original filter -> keeps DND during pause -> restores on normal stop
        var persistedBackup = -1
        val gateway = FakeDndGateway(granted = true, currentFilter = DndSessionController.FILTER_ALL)
        val controller = DndSessionController(
            gateway = gateway,
            saveBackupFilter = { persistedBackup = it },
            clearBackupFilter = { persistedBackup = -1 }
        )

        assertTrue(controller.onRecordingStart(autoDndEnabled = true))
        assertEquals(DndSessionController.FILTER_ALARMS, gateway.currentFilter)
        assertEquals(DndSessionController.FILTER_ALL, controller.savedOriginalFilter)
        assertEquals(DndSessionController.FILTER_ALL, persistedBackup)

        // Pause & resume must keep DND active (no pop-up leaks)
        controller.onPause()
        assertEquals(DndSessionController.FILTER_ALARMS, gateway.currentFilter)
        controller.onResume()
        assertEquals(DndSessionController.FILTER_ALARMS, gateway.currentFilter)

        // Normal stop restores FILTER_ALL; second call in onDestroy is idempotent
        assertTrue(controller.restore())
        assertEquals(DndSessionController.FILTER_ALL, gateway.currentFilter)
        assertEquals(-1, persistedBackup)
        assertNull(controller.savedOriginalFilter)
        assertFalse(controller.restore())
        assertEquals(listOf(DndSessionController.FILTER_ALARMS, DndSessionController.FILTER_ALL), gateway.history)

        // 3) Abnormal MediaProjection.Callback.onStop from custom FILTER_PRIORITY restores FILTER_PRIORITY
        gateway.currentFilter = DndSessionController.FILTER_PRIORITY
        gateway.history.clear()
        try {
            assertTrue(controller.onRecordingStart(autoDndEnabled = true))
            assertEquals(DndSessionController.FILTER_ALARMS, gateway.currentFilter)
            throw RuntimeException("Simulated MediaProjection abnormal stop")
        } catch (_: RuntimeException) {
            // Expected abnormal exit
        } finally {
            assertTrue(controller.restore())
        }
        assertEquals(DndSessionController.FILTER_PRIORITY, gateway.currentFilter)
    }

    @Test
    fun controlModePolicySuppressesOverlayInNotificationModeAndSynchronizesStates() {
        // Notification-hidden mode never prompts for overlay permission and never mounts floating window
        assertFalse(ControlModePolicy.isFloatingAllowed(ControlModePolicy.MODE_NOTIFICATION_HIDDEN))
        assertFalse(
            ControlModePolicy.shouldPromptOverlayPermissionOnStart(
                controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
                canDrawOverlays = false,
                alreadyConsidered = false
            )
        )
        assertFalse(
            ControlModePolicy.shouldShowSessionOverlay(
                controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
                persistentOverlayActive = false,
                canDrawOverlays = true
            )
        )

        // Floating mode shows session capsule when granted and persistent ball isn't already active
        assertTrue(ControlModePolicy.isFloatingAllowed(ControlModePolicy.MODE_FLOATING))
        assertTrue(
            ControlModePolicy.shouldShowSessionOverlay(
                controlMode = ControlModePolicy.MODE_FLOATING,
                persistentOverlayActive = false,
                canDrawOverlays = true
            )
        )
        assertFalse(
            ControlModePolicy.shouldShowSessionOverlay(
                controlMode = ControlModePolicy.MODE_FLOATING,
                persistentOverlayActive = true,
                canDrawOverlays = true
            )
        )

        // Notification resume applies 350ms anti-ghosting delay (injectable 0ms in tests); floating resume is 0ms
        assertEquals(350L, ControlModePolicy.resumeDelayMs(fromNotification = true))
        assertEquals(0L, ControlModePolicy.resumeDelayMs(fromNotification = true, configuredDelayMs = 0L))
        assertEquals(0L, ControlModePolicy.resumeDelayMs(fromNotification = false))

        // Synchronized action states across RECORDING, PAUSED, and SAVING
        val recording = ControlModePolicy.actionsForState(RecState.S.RECORDING)
        assertTrue(recording.showPause)
        assertFalse(recording.showResume)
        assertTrue(recording.showStop)
        assertFalse(recording.timerFrozen)
        assertFalse(recording.indicatorAmber)

        val paused = ControlModePolicy.actionsForState(RecState.S.PAUSED)
        assertFalse(paused.showPause)
        assertTrue(paused.showResume)
        assertTrue(paused.showStop)
        assertTrue(paused.timerFrozen)
        assertTrue(paused.indicatorAmber)

        val saving = ControlModePolicy.actionsForState(RecState.S.SAVING)
        assertFalse(saving.showPause)
        assertFalse(saving.showResume)
        assertFalse(saving.showStop)
        assertTrue(saving.timerFrozen)
    }

    @Test
    fun switchingToNotificationModeImmediatelyStopsPersistentAndSessionOverlays() {
        // While recording/active, switching to Notification mode immediately hides active overlays
        val toNotificationWhileRecording = ControlModePolicy.resolveModeSelection(
            controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
            canDrawOverlays = true,
            fromUser = true,
            recorderState = RecState.S.RECORDING
        )
        assertTrue(toNotificationWhileRecording.hideRecordingOverlayWindow)
        assertFalse(toNotificationWhileRecording.enablePersistentOverlay)
        assertFalse(toNotificationWhileRecording.promptOverlayPermission)
        assertTrue(toNotificationWhileRecording.checkNotificationPermission)

        // While idle with overlay permission granted, Notification mode keeps the standby ball for 1-tap start
        val toNotificationWhileIdle = ControlModePolicy.resolveModeSelection(
            controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
            canDrawOverlays = true,
            fromUser = true,
            recorderState = RecState.S.IDLE
        )
        assertTrue(toNotificationWhileIdle.enablePersistentOverlay)
        assertFalse(toNotificationWhileIdle.stopAllOverlays)
        assertFalse(toNotificationWhileIdle.hideRecordingOverlayWindow)
        assertFalse(toNotificationWhileIdle.promptOverlayPermission)
        assertTrue(toNotificationWhileIdle.checkNotificationPermission)

        assertFalse(ControlModePolicy.isFloatingAllowed(ControlModePolicy.MODE_NOTIFICATION_HIDDEN))
        assertFalse(
            ControlModePolicy.shouldShowSessionOverlay(
                controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
                persistentOverlayActive = true,
                canDrawOverlays = true
            )
        )
        assertFalse(
            ControlModePolicy.shouldShowSessionOverlay(
                controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
                persistentOverlayActive = false,
                canDrawOverlays = true
            )
        )

        val toFloatingWithoutPerm = ControlModePolicy.resolveModeSelection(
            controlMode = ControlModePolicy.MODE_FLOATING,
            canDrawOverlays = false,
            fromUser = true
        )
        assertTrue(toFloatingWithoutPerm.stopAllOverlays)
        assertFalse(toFloatingWithoutPerm.enablePersistentOverlay)
        assertTrue(toFloatingWithoutPerm.promptOverlayPermission)
        assertFalse(toFloatingWithoutPerm.checkNotificationPermission)

        val toFloatingWithPerm = ControlModePolicy.resolveModeSelection(
            controlMode = ControlModePolicy.MODE_FLOATING,
            canDrawOverlays = true,
            fromUser = true
        )
        assertFalse(toFloatingWithPerm.stopAllOverlays)
        assertTrue(toFloatingWithPerm.enablePersistentOverlay)
        assertFalse(toFloatingWithPerm.promptOverlayPermission)
    }

    @Test
    fun notificationPermissionAndChannelChecksRequestOrBlockStartWhenMissing() {
        // 1) Android 13+ first-time switch to Notification mode -> runtime permission request
        assertEquals(
            ControlModePolicy.NotificationCheckAction.REQUEST_RUNTIME_PERMISSION,
            ControlModePolicy.evaluateNotificationCheck(
                sdkInt = 34,
                postNotificationsGranted = false,
                appNotificationsEnabled = false,
                channelBlocked = false,
                permissionRequestedBefore = false,
                shouldShowRationale = false
            )
        )
        // 2) Android 13+ denied once (rationale = true) -> still requests runtime permission
        assertEquals(
            ControlModePolicy.NotificationCheckAction.REQUEST_RUNTIME_PERMISSION,
            ControlModePolicy.evaluateNotificationCheck(
                sdkInt = 34,
                postNotificationsGranted = false,
                appNotificationsEnabled = false,
                channelBlocked = false,
                permissionRequestedBefore = true,
                shouldShowRationale = true
            )
        )
        // 3) Android 13+ permanently denied -> opens system app notification settings
        assertEquals(
            ControlModePolicy.NotificationCheckAction.OPEN_NOTIFICATION_SETTINGS,
            ControlModePolicy.evaluateNotificationCheck(
                sdkInt = 34,
                postNotificationsGranted = false,
                appNotificationsEnabled = false,
                channelBlocked = false,
                permissionRequestedBefore = true,
                shouldShowRationale = false
            )
        )
        // 4) Permission granted (or API < 33), but system notification master toggle or v2 channel disabled
        assertEquals(
            ControlModePolicy.NotificationCheckAction.OPEN_NOTIFICATION_SETTINGS,
            ControlModePolicy.evaluateNotificationCheck(
                sdkInt = 31,
                postNotificationsGranted = true,
                appNotificationsEnabled = false,
                channelBlocked = false,
                permissionRequestedBefore = false,
                shouldShowRationale = false
            )
        )
        assertEquals(
            ControlModePolicy.NotificationCheckAction.OPEN_NOTIFICATION_SETTINGS,
            ControlModePolicy.evaluateNotificationCheck(
                sdkInt = 34,
                postNotificationsGranted = true,
                appNotificationsEnabled = true,
                channelBlocked = true,
                permissionRequestedBefore = true,
                shouldShowRationale = false
            )
        )
        // 5) Fully authorized and channel active -> READY
        assertEquals(
            ControlModePolicy.NotificationCheckAction.READY,
            ControlModePolicy.evaluateNotificationCheck(
                sdkInt = 34,
                postNotificationsGranted = true,
                appNotificationsEnabled = true,
                channelBlocked = false,
                permissionRequestedBefore = true,
                shouldShowRationale = false
            )
        )

        // Start guard blocks silent start in Notification mode when notifications are missing
        assertTrue(
            ControlModePolicy.shouldBlockStartForMissingNotification(
                controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
                notificationReady = false
            )
        )
        assertFalse(
            ControlModePolicy.shouldBlockStartForMissingNotification(
                controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
                notificationReady = true
            )
        )
        assertFalse(
            ControlModePolicy.shouldBlockStartForMissingNotification(
                controlMode = ControlModePolicy.MODE_FLOATING,
                notificationReady = false
            )
        )
        assertEquals("recording_control_v2", ControlModePolicy.RECORDING_CONTROL_CHANNEL_ID)
    }

    @Test
    fun notificationTimerTextIncrementsWhileRecordingFreezesOnPauseAndContinuesOnResume() {
        val timeline = RecordingTimeline()
        val t0Us = 10_000_000L
        timeline.start(t0Us)

        fun titleAt(state: RecState.S, nowUs: Long): String {
            val activeMs = timeline.elapsedActiveUs(nowUs) / 1_000L
            return ControlModePolicy.formatNotificationTitle(
                state = state,
                elapsedMs = activeMs,
                recordingLabel = "正在录制",
                pausedLabel = "已暂停",
                savingLabel = "保存中…",
                waitLabel = "准备录制…"
            )
        }

        // Recording: 0s -> 01:24 -> 01:25
        assertEquals("正在录制 · 00:00", titleAt(RecState.S.RECORDING, t0Us))
        assertEquals("正在录制 · 01:24", titleAt(RecState.S.RECORDING, t0Us + 84_000_000L))
        assertEquals("正在录制 · 01:25", titleAt(RecState.S.RECORDING, t0Us + 85_000_000L))

        // Pause at 85s for 40s -> frozen at 01:25 throughout pause
        val pauseAtUs = t0Us + 85_000_000L
        assertTrue(timeline.pause(pauseAtUs))
        assertEquals("已暂停 · 01:25", titleAt(RecState.S.PAUSED, pauseAtUs))
        assertEquals("已暂停 · 01:25", titleAt(RecState.S.PAUSED, pauseAtUs + 15_000_000L))
        assertEquals("已暂停 · 01:25", titleAt(RecState.S.PAUSED, pauseAtUs + 40_000_000L))

        // Resume at 125s -> continues cleanly from 01:25 -> 01:26 -> 02:00
        val resumeAtUs = pauseAtUs + 40_000_000L
        assertTrue(timeline.resume(resumeAtUs))
        assertEquals("正在录制 · 01:25", titleAt(RecState.S.RECORDING, resumeAtUs))
        assertEquals("正在录制 · 01:26", titleAt(RecState.S.RECORDING, resumeAtUs + 1_000_000L))
        assertEquals("正在录制 · 02:00", titleAt(RecState.S.RECORDING, resumeAtUs + 35_000_000L))
    }

    @Test
    fun notificationModeStandbyBallLifecycleHidesBeforeFirstFrameAndRestoresOnAllStopPaths() {
        val sm = NotificationOverlayStateMachine()
        sm.configure(
            mode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
            overlayPermissionGranted = true
        )

        // 1) Idle with overlay permission -> standby ball is visible for 1-tap start in games
        assertTrue(sm.isOverlayWindowVisible)
        assertTrue(
            ControlModePolicy.shouldShowStandbyBallInIdle(
                controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
                canDrawOverlays = true,
                recorderState = RecState.S.IDLE
            )
        )

        // 2) Capture authorized -> ball immediately disappears + 150ms clear-screen buffer before frame 1
        val clearBufferMs = sm.onCaptureAuthorized(nowMs = 2_000L, screenCapture = true)
        assertFalse(sm.isOverlayWindowVisible)
        assertEquals(150L, clearBufferMs)
        assertEquals(2_000L, sm.lastHiddenAtMs)
        val deadlineMs = ControlModePolicy.computeCaptureStartDeadlineMs(
            projecting = true,
            screenCapture = true,
            controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
            consentAtMs = 1_700L,
            nowMs = 2_020L,
            postConsentDelayMs = 400L,
            lastOverlayHiddenAtMs = sm.lastHiddenAtMs,
            overlayClearDelayMs = 150L
        )
        assertEquals(2_150L, deadlineMs)

        // Injectable 0ms clear delay works cleanly for fast test setups
        val zeroDelaySm = NotificationOverlayStateMachine(clearDelayMs = 0L).apply {
            configure(ControlModePolicy.MODE_NOTIFICATION_HIDDEN, overlayPermissionGranted = true)
        }
        assertEquals(0L, zeroDelaySm.onCaptureAuthorized(nowMs = 500L, screenCapture = true))
        assertFalse(zeroDelaySm.isOverlayWindowVisible)

        // 3) Countdown -> Recording -> Pause -> Resume -> Saving: 100% zero floating window
        sm.onCountdownStarted()
        assertFalse(sm.isOverlayWindowVisible)
        sm.onRecordingStarted()
        assertFalse(sm.isOverlayWindowVisible)
        sm.onPaused()
        assertFalse(sm.isOverlayWindowVisible)
        sm.onResumed()
        assertFalse(sm.isOverlayWindowVisible)
        sm.onSaving()
        assertFalse(sm.isOverlayWindowVisible)

        // 4) Normal stop automatically restores standby ball
        sm.onStoppedOrAborted()
        assertTrue(sm.isOverlayWindowVisible)

        // 5) Next session interrupted by abnormal MediaProjection.Callback.onStop() also restores standby ball
        assertEquals(150L, sm.onCaptureAuthorized(nowMs = 9_000L, screenCapture = true))
        sm.onRecordingStarted()
        assertFalse(sm.isOverlayWindowVisible)
        sm.onStoppedOrAborted() // abnormal onStop / low-storage stop cleanup
        assertTrue(sm.isOverlayWindowVisible)
    }

    @Test
    fun notificationModeWithoutOverlayPermissionDegradesGracefullyWithoutPromptOrCrash() {
        val directive = ControlModePolicy.resolveModeSelection(
            controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
            canDrawOverlays = false,
            fromUser = true,
            recorderState = RecState.S.IDLE
        )
        assertFalse(directive.promptOverlayPermission)
        assertFalse(directive.enablePersistentOverlay)
        assertTrue(directive.stopAllOverlays)
        assertTrue(directive.checkNotificationPermission)
        assertFalse(
            ControlModePolicy.shouldPromptOverlayPermissionOnStart(
                controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
                canDrawOverlays = false,
                alreadyConsidered = false
            )
        )

        val sm = NotificationOverlayStateMachine()
        sm.configure(
            mode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN,
            overlayPermissionGranted = false
        )
        assertFalse(sm.isOverlayWindowVisible)
        assertEquals(0L, sm.onCaptureAuthorized(nowMs = 1_000L, screenCapture = true))
        sm.onRecordingStarted()
        assertFalse(sm.isOverlayWindowVisible)
        sm.onPaused()
        assertFalse(sm.isOverlayWindowVisible)
        sm.onStoppedOrAborted()
        assertFalse(sm.isOverlayWindowVisible)
    }

    @Test
    fun floatingCapsuleMinimalistHighTransparencyAndExpandAutoCollapseTransitions() {
        // 1) Normal recording state: pure compact clock, high transparency (0.32..0.42), no extra buttons or dot
        val compactRecording = ControlModePolicy.resolveCapsuleVisualState(
            state = RecState.S.RECORDING,
            controlsExpanded = false
        )
        assertTrue(compactRecording.alpha in 0.32f..0.42f)
        assertFalse(compactRecording.showActionButtons)
        assertFalse(compactRecording.showStatusDot)
        assertFalse(compactRecording.amberClock)
        assertTrue(compactRecording.compactHeight)

        // 2) Normal paused state: compact frozen amber clock, high transparency (0.32..0.42), no buttons
        val compactPaused = ControlModePolicy.resolveCapsuleVisualState(
            state = RecState.S.PAUSED,
            controlsExpanded = false
        )
        assertTrue(compactPaused.alpha in 0.32f..0.42f)
        assertFalse(compactPaused.showActionButtons)
        assertFalse(compactPaused.showStatusDot)
        assertTrue(compactPaused.amberClock)
        assertTrue(compactPaused.compactHeight)

        // 3) Tap to expand: high readability (0.90..0.95) with Pause/Resume & Stop controls
        val expandedRecording = ControlModePolicy.resolveCapsuleVisualState(
            state = RecState.S.RECORDING,
            controlsExpanded = true
        )
        assertTrue(expandedRecording.alpha in 0.90f..0.95f)
        assertTrue(expandedRecording.showActionButtons)
        assertTrue(expandedRecording.showStatusDot)
        assertFalse(expandedRecording.compactHeight)

        val expandedPaused = ControlModePolicy.resolveCapsuleVisualState(
            state = RecState.S.PAUSED,
            controlsExpanded = true
        )
        assertTrue(expandedPaused.alpha in 0.90f..0.95f)
        assertTrue(expandedPaused.showActionButtons)
        assertTrue(expandedPaused.amberClock)
        assertFalse(expandedPaused.compactHeight)

        // 4) Auto-collapse after 3s timeout returns to compact low-alpha timer
        assertEquals(3_000L, ControlModePolicy.CAPSULE_AUTO_COLLAPSE_MS)
        val afterCollapse = ControlModePolicy.resolveCapsuleVisualState(
            state = RecState.S.RECORDING,
            controlsExpanded = false
        )
        assertEquals(compactRecording, afterCollapse)
    }

    @Test
    fun android7To17ApiCompatibilityBoundariesMatchPlatformRules() {
        // Android 7.0–7.1 (API 24–25): TYPE_PHONE, no notification channels, legacy storage, mic/mute fallback
        for (sdk in listOf(24, 25)) {
            @Suppress("DEPRECATION")
            assertEquals(WindowManager.LayoutParams.TYPE_PHONE, AndroidCompatPolicy.overlayWindowType(sdk))
            assertFalse(AndroidCompatPolicy.supportsNotificationChannels(sdk))
            assertTrue(AndroidCompatPolicy.requiresLegacyWriteStoragePermission(sdk))
            assertFalse(AndroidCompatPolicy.supportsAudioPlaybackCapture(sdk))
            assertFalse(AndroidCompatPolicy.requiresRuntimePostNotifications(sdk))
            assertFalse(AndroidCompatPolicy.requiresExplicitReceiverExportFlags(sdk))
            assertEquals(0, AndroidCompatPolicy.recorderForegroundServiceTypes(sdk, projecting = true, captureMic = true))
        }

        // Android 8.0–9 (API 26–28): TYPE_APPLICATION_OVERLAY, notification channels, legacy storage, no AudioPlaybackCapture
        for (sdk in listOf(26, 27, 28)) {
            assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, AndroidCompatPolicy.overlayWindowType(sdk))
            assertTrue(AndroidCompatPolicy.supportsNotificationChannels(sdk))
            assertTrue(AndroidCompatPolicy.requiresLegacyWriteStoragePermission(sdk))
            assertFalse(AndroidCompatPolicy.supportsAudioPlaybackCapture(sdk))
            assertFalse(AndroidCompatPolicy.requiresRuntimePostNotifications(sdk))
        }

        // Android 10–12L (API 29–32): AudioPlaybackCapture supported, scoped storage, no POST_NOTIFICATIONS runtime perm
        for (sdk in 29..32) {
            assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, AndroidCompatPolicy.overlayWindowType(sdk))
            assertTrue(AndroidCompatPolicy.supportsAudioPlaybackCapture(sdk))
            assertFalse(AndroidCompatPolicy.requiresLegacyWriteStoragePermission(sdk))
            assertFalse(AndroidCompatPolicy.requiresRuntimePostNotifications(sdk))
            val expectedFgs = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                if (sdk >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            assertEquals(expectedFgs, AndroidCompatPolicy.recorderForegroundServiceTypes(sdk, projecting = true, captureMic = true))
        }

        // Android 13 (API 33): runtime POST_NOTIFICATIONS + explicit receiver export flags
        assertTrue(AndroidCompatPolicy.requiresRuntimePostNotifications(33))
        assertTrue(AndroidCompatPolicy.requiresExplicitReceiverExportFlags(33))
        assertEquals(0, AndroidCompatPolicy.overlayForegroundServiceType(33))
        assertFalse(AndroidCompatPolicy.shouldForceDefaultDisplayCapture(33, fullScreenOnlyOptIn = true))

        // Android 14–17 (API 34–37): mediaProjection|microphone FGS, specialUse overlay FGS,
        // and default createScreenCaptureIntent() keeps native single-app vs entire-screen options
        for (sdk in 34..37) {
            assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                AndroidCompatPolicy.recorderForegroundServiceTypes(sdk, projecting = true, captureMic = true)
            )
            assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                AndroidCompatPolicy.overlayForegroundServiceType(sdk)
            )
            assertFalse(AndroidCompatPolicy.shouldForceDefaultDisplayCapture(sdk))
            assertTrue(AndroidCompatPolicy.shouldForceDefaultDisplayCapture(sdk, fullScreenOnlyOptIn = true))
        }
    }
}
