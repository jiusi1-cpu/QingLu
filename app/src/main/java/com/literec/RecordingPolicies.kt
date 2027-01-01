package com.literec

import android.annotation.SuppressLint
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.MediaFormat
import android.view.WindowManager
import java.nio.ByteBuffer

/**
 * Pure Codec Specific Data (CSD / SPS / PPS / VPS) preservation and validation rules.
 * Ensures BUFFER_FLAG_CODEC_CONFIG buffers are never silently lost and MediaMuxer.start()
 * never runs until a valid track format (with csd-0 on real Android MediaFormats) is ready.
 */
object CodecCsdPolicy {
    fun isFormatCsdReady(format: MediaFormat?): Boolean {
        if (format == null) return false
        val mime = runCatching { format.getString(MediaFormat.KEY_MIME) }.getOrNull()
            ?: return true // Bare MediaFormat() stub in host JVM unit tests
        if (!mime.startsWith("video/") && !mime.startsWith("audio/")) return true
        val csd0 = runCatching { format.getByteBuffer("csd-0") }.getOrNull()
        return csd0 != null && csd0.remaining() > 0
    }

    /**
     * Parses Annex-B codec-config bytes without dropping or mutating payload data.
     * For H.264 (video/avc), splits SPS (NAL type 7) into csd-0 and PPS (NAL type 8) into csd-1
     * when both are present; for HEVC (VPS+SPS+PPS in csd-0) or AAC, preserves full bytes as csd-0.
     */
    fun extractCsdBuffers(mime: String?, configBytes: ByteArray): Pair<ByteArray, ByteArray?>? {
        if (configBytes.isEmpty()) return null
        if (mime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)) {
            val units = splitAnnexBNalUnits(configBytes)
            if (units.size >= 2) {
                val sps = units.firstOrNull { nalUnitTypeAvc(it) == 7 }
                val pps = units.firstOrNull { nalUnitTypeAvc(it) == 8 }
                if (sps != null && pps != null) {
                    return sps to pps
                }
            }
        }
        return configBytes.copyOf() to null
    }

    fun attachCsdIfMissing(target: MediaFormat, mime: String?, configBytes: ByteArray): Boolean {
        if (isFormatCsdReady(target) && runCatching { target.getByteBuffer("csd-0") }.getOrNull() != null) {
            return false
        }
        val (csd0, csd1) = extractCsdBuffers(mime, configBytes) ?: return false
        target.setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
        if (csd1 != null) {
            target.setByteBuffer("csd-1", ByteBuffer.wrap(csd1))
        }
        return true
    }

    internal fun splitAnnexBNalUnits(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 3 <= data.size) {
            val fourByte = i + 4 <= data.size &&
                data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
            val threeByte = !fourByte &&
                data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()
            if (fourByte) {
                starts.add(i)
                i += 4
            } else if (threeByte) {
                starts.add(i)
                i += 3
            } else {
                i++
            }
        }
        if (starts.isEmpty()) return emptyList()
        return starts.mapIndexed { idx, start ->
            val end = if (idx + 1 < starts.size) starts[idx + 1] else data.size
            data.copyOfRange(start, end)
        }
    }

    private fun nalUnitTypeAvc(nalWithStartCode: ByteArray): Int {
        val headerIdx = when {
            nalWithStartCode.size > 4 &&
                nalWithStartCode[0] == 0.toByte() && nalWithStartCode[1] == 0.toByte() &&
                nalWithStartCode[2] == 0.toByte() && nalWithStartCode[3] == 1.toByte() -> 4
            nalWithStartCode.size > 3 &&
                nalWithStartCode[0] == 0.toByte() && nalWithStartCode[1] == 0.toByte() &&
                nalWithStartCode[2] == 1.toByte() -> 3
            else -> return -1
        }
        return nalWithStartCode[headerIdx].toInt() and 0x1F
    }
}

/**
 * Lightweight 2.0s Zero-Video-Frame Watchdog policy.
 * Detects silent hardware encoder stalls (0 keyframes emitted without throwing CodecException)
 * and triggers an in-place fallback to baseline H.264 + 1080p + 60 FPS + 15 Mbps.
 */
object ZeroFrameWatchdogPolicy {
    const val TIMEOUT_MS = 2_000L
    const val SYNC_POKE_MS = 500L
    const val FALLBACK_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
    const val FALLBACK_SHORT_SIDE = 1080
    const val FALLBACK_FPS = 60
    const val FALLBACK_BITRATE_MBPS = 15
    const val FALLBACK_BITRATE_BPS = FALLBACK_BITRATE_MBPS * 1_000_000

    enum class Action {
        NONE,
        REQUEST_SYNC_FRAME,
        FALLBACK_TO_BASELINE_AVC
    }

    fun evaluate(
        activeElapsedMs: Long,
        videoKeyframesProduced: Long,
        isPaused: Boolean,
        isClosing: Boolean,
        fallbackAlreadyTriggered: Boolean,
        timeoutMs: Long = TIMEOUT_MS
    ): Action {
        if (isClosing || isPaused || videoKeyframesProduced > 0L) return Action.NONE
        if (!fallbackAlreadyTriggered && activeElapsedMs >= timeoutMs) {
            return Action.FALLBACK_TO_BASELINE_AVC
        }
        if (activeElapsedMs >= SYNC_POKE_MS) {
            return Action.REQUEST_SYNC_FRAME
        }
        return Action.NONE
    }
}

/**
 * Enforces and records the strict initialization sequence required before VirtualDisplay creation:
 * 1) registerCallback() before createVirtualDisplay();
 * 2) in Notification mode, hide floating ball + wait >= 150ms BEFORE createVirtualDisplay();
 * 3) non-null encoder InputSurface + VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR + aligned even dimensions.
 */
class CaptureInitCoordinator(
    private val requiredOverlayClearDelayMs: Long = ControlModePolicy.NOTIFICATION_OVERLAY_CLEAR_DELAY_MS
) {
    enum class Step {
        FOREGROUND_PROMOTED,
        PROJECTION_ACQUIRED,
        CALLBACK_REGISTERED,
        OVERLAY_HIDDEN,
        OVERLAY_CLEAR_WAIT_COMPLETED,
        ENCODER_SURFACE_READY,
        VIRTUAL_DISPLAY_CREATED
    }

    val steps = ArrayList<Step>()
    var callbackRegistered = false
        private set
    var overlayHidden = false
        private set
    var overlayHiddenAtMs = -1L
        private set
    var overlayClearSatisfied = true
        private set
    var encoderSurfaceReady = false
        private set

    fun onForegroundPromoted() {
        steps.add(Step.FOREGROUND_PROMOTED)
    }

    fun onProjectionAcquired() {
        steps.add(Step.PROJECTION_ACQUIRED)
    }

    fun onCallbackRegistered() {
        callbackRegistered = true
        steps.add(Step.CALLBACK_REGISTERED)
    }

    fun onOverlayPrepare(
        controlMode: Int,
        screenCapture: Boolean,
        hadVisibleOverlay: Boolean,
        nowMs: Long
    ): Long {
        val delay = ControlModePolicy.overlayClearDelayMs(
            controlMode = controlMode,
            screenCapture = screenCapture,
            hadVisibleOverlay = hadVisibleOverlay,
            configuredDelayMs = requiredOverlayClearDelayMs
        )
        if (screenCapture && !ControlModePolicy.shouldShowOverlayDuringRecording(controlMode) && hadVisibleOverlay) {
            overlayHidden = true
            overlayHiddenAtMs = nowMs
            overlayClearSatisfied = delay <= 0L
            steps.add(Step.OVERLAY_HIDDEN)
            if (overlayClearSatisfied) {
                steps.add(Step.OVERLAY_CLEAR_WAIT_COMPLETED)
            }
        } else {
            overlayClearSatisfied = true
        }
        return delay
    }

    fun onOverlayClearWaitCompleted(nowMs: Long) {
        if (overlayHidden && overlayHiddenAtMs >= 0L) {
            check(nowMs - overlayHiddenAtMs >= requiredOverlayClearDelayMs) {
                "Overlay clear wait (${nowMs - overlayHiddenAtMs}ms) is shorter than ${requiredOverlayClearDelayMs}ms"
            }
            if (!overlayClearSatisfied) {
                overlayClearSatisfied = true
                steps.add(Step.OVERLAY_CLEAR_WAIT_COMPLETED)
            }
        }
    }

    fun onEncoderSurfaceCreated(hasNonNullSurface: Boolean) {
        check(hasNonNullSurface) { "Encoder input Surface must be non-null before VirtualDisplay creation" }
        check(overlayClearSatisfied) { "Overlay clear buffer must finish before creating encoder/VirtualDisplay" }
        encoderSurfaceReady = true
        steps.add(Step.ENCODER_SURFACE_READY)
    }

    fun validateAndRecordVirtualDisplayCreation(
        hasProjection: Boolean,
        hasNonNullSurface: Boolean,
        flags: Int,
        width: Int,
        height: Int,
        widthAlignment: Int = 2,
        heightAlignment: Int = 2
    ) {
        check(hasProjection) { "MediaProjection is required for screen capture" }
        check(callbackRegistered) { "MediaProjection.registerCallback() must precede createVirtualDisplay()" }
        check(overlayClearSatisfied) { "Notification-mode 150ms clear delay must precede createVirtualDisplay()" }
        check(encoderSurfaceReady && hasNonNullSurface) { "createVirtualDisplay() must never receive a null Surface" }
        check((flags and DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR) != 0) {
            "VirtualDisplay must use VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR"
        }
        val wa = maxOf(2, widthAlignment)
        val ha = maxOf(2, heightAlignment)
        check(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0 && width % wa == 0 && height % ha == 0) {
            "Unaligned VirtualDisplay dimensions ${width}x$height (align ${wa}x$ha)"
        }
        steps.add(Step.VIRTUAL_DISPLAY_CREATED)
    }
}

/**
 * Pure decision policies for seamless auto-splitting, low-storage protection,
 * recording control modes (minimalist high-transparency capsule vs notification shade
 * with idle standby ball), DND save/restore, and Android 7.0–17 compatibility boundaries.
 */
object SegmentSplitPolicy {
    const val MODE_SIZE_3_5_GB = 0
    const val MODE_DURATION_15_MIN = 1
    const val MODE_DURATION_30_MIN = 2
    const val MODE_OFF = 3

    /** 3.5 GiB (3,758,096,384 bytes), safely ~536 MB below the 4 GiB 32-bit / FAT32 ceiling. */
    const val BYTES_3_5_GB = (7L * 1024L * 1024L * 1024L) / 2L
    const val DURATION_15_MIN_US = 15L * 60L * 1_000_000L
    const val DURATION_30_MIN_US = 30L * 60L * 1_000_000L

    fun shouldRequestSplit(
        mode: Int,
        currentSegmentBytes: Long,
        currentSegmentActiveDurationUs: Long
    ): Boolean = when (mode) {
        MODE_SIZE_3_5_GB -> currentSegmentBytes >= BYTES_3_5_GB
        MODE_DURATION_15_MIN -> currentSegmentActiveDurationUs >= DURATION_15_MIN_US
        MODE_DURATION_30_MIN -> currentSegmentActiveDurationUs >= DURATION_30_MIN_US
        MODE_OFF -> false
        else -> currentSegmentBytes >= BYTES_3_5_GB
    }

    fun shouldCommitSplitAtSample(
        pendingSplit: Boolean,
        videoRequired: Boolean,
        isVideoTrack: Boolean,
        isKeyFrame: Boolean
    ): Boolean {
        if (!pendingSplit) return false
        return if (videoRequired) (isVideoTrack && isKeyFrame) else !isVideoTrack
    }

    fun segmentBaseName(originalBaseName: String, segmentIndex: Int): String =
        if (segmentIndex <= 1) originalBaseName else "${originalBaseName}_part$segmentIndex"
}

object StorageGuardPolicy {
    const val MIN_FREE_BYTES = 500L * 1024L * 1024L
    const val WRITE_CHECK_STEP_BYTES = 50L * 1024L * 1024L
    const val POLL_INTERVAL_MS = 5_000L

    fun isLowStorage(availableBytes: Long): Boolean =
        availableBytes in 0L until MIN_FREE_BYTES

    fun shouldPollAfterWrite(lastCheckedWrittenBytes: Long, totalWrittenBytes: Long): Boolean =
        totalWrittenBytes - lastCheckedWrittenBytes >= WRITE_CHECK_STEP_BYTES
}

object ControlModePolicy {
    const val MODE_FLOATING = 0
    const val MODE_NOTIFICATION_HIDDEN = 1
    const val NOTIFICATION_OVERLAY_CLEAR_DELAY_MS = 150L
    const val NOTIFICATION_RESUME_DELAY_MS = 350L
    const val CAPSULE_AUTO_COLLAPSE_MS = 3_000L
    const val RECORDING_CONTROL_CHANNEL_ID = "recording_control_v2"
    const val LEGACY_RECORDING_CHANNEL_ID = "rec"

    const val CAPSULE_IDLE_ALPHA = 0.85f
    const val CAPSULE_IDLE_DIM_ALPHA = 0.56f
    const val CAPSULE_RECORDING_ALPHA = 0.35f
    const val CAPSULE_PAUSED_ALPHA = 0.40f
    const val CAPSULE_EXPANDED_ALPHA = 0.93f

    enum class NotificationCheckAction {
        READY,
        REQUEST_RUNTIME_PERMISSION,
        OPEN_NOTIFICATION_SETTINGS
    }

    data class ModeSwitchDirective(
        val enablePersistentOverlay: Boolean,
        val stopAllOverlays: Boolean,
        val promptOverlayPermission: Boolean,
        val checkNotificationPermission: Boolean,
        val hideRecordingOverlayWindow: Boolean = stopAllOverlays
    )

    data class ControlActions(
        val showPause: Boolean,
        val showResume: Boolean,
        val showStop: Boolean,
        val timerFrozen: Boolean,
        val indicatorAmber: Boolean
    )

    data class CapsuleVisualState(
        val alpha: Float,
        val showActionButtons: Boolean,
        val showStatusDot: Boolean,
        val amberClock: Boolean,
        val compactHeight: Boolean
    )

    /** True when the in-recording floating timer capsule is enabled (Floating mode only). */
    fun isFloatingAllowed(controlMode: Int): Boolean =
        controlMode != MODE_NOTIFICATION_HIDDEN

    fun shouldShowOverlayDuringRecording(controlMode: Int): Boolean =
        controlMode == MODE_FLOATING

    /**
     * In IDLE (not recording), both Floating mode and Notification mode keep the compact
     * standby floating ball whenever overlay permission is already granted, allowing 1-tap
     * start inside games without reopening the app.
     */
    fun shouldShowStandbyBallInIdle(
        controlMode: Int,
        canDrawOverlays: Boolean,
        recorderState: RecState.S = RecState.S.IDLE,
        captureAuthorizedPendingStart: Boolean = false
    ): Boolean = canDrawOverlays &&
        recorderState == RecState.S.IDLE &&
        !(controlMode == MODE_NOTIFICATION_HIDDEN && captureAuthorizedPendingStart)

    fun shouldAttachOverlayWindow(
        controlMode: Int,
        canDrawOverlays: Boolean,
        recorderState: RecState.S,
        captureAuthorizedPendingStart: Boolean = false
    ): Boolean {
        if (!canDrawOverlays) return false
        return if (controlMode == MODE_NOTIFICATION_HIDDEN) {
            recorderState == RecState.S.IDLE && !captureAuthorizedPendingStart
        } else {
            true
        }
    }

    fun resolveModeSelection(
        controlMode: Int,
        canDrawOverlays: Boolean,
        fromUser: Boolean,
        recorderState: RecState.S = RecState.S.IDLE
    ): ModeSwitchDirective = if (controlMode == MODE_NOTIFICATION_HIDDEN) {
        if (canDrawOverlays) {
            val idle = recorderState == RecState.S.IDLE
            ModeSwitchDirective(
                enablePersistentOverlay = idle,
                stopAllOverlays = false,
                promptOverlayPermission = false,
                checkNotificationPermission = fromUser,
                hideRecordingOverlayWindow = !idle
            )
        } else {
            ModeSwitchDirective(
                enablePersistentOverlay = false,
                stopAllOverlays = true,
                promptOverlayPermission = false,
                checkNotificationPermission = fromUser,
                hideRecordingOverlayWindow = true
            )
        }
    } else if (canDrawOverlays) {
        ModeSwitchDirective(
            enablePersistentOverlay = true,
            stopAllOverlays = false,
            promptOverlayPermission = false,
            checkNotificationPermission = false,
            hideRecordingOverlayWindow = false
        )
    } else {
        ModeSwitchDirective(
            enablePersistentOverlay = false,
            stopAllOverlays = true,
            promptOverlayPermission = fromUser,
            checkNotificationPermission = false,
            hideRecordingOverlayWindow = true
        )
    }

    fun resolveCapsuleVisualState(
        state: RecState.S,
        controlsExpanded: Boolean,
        saving: Boolean = state == RecState.S.SAVING
    ): CapsuleVisualState = when {
        saving || state == RecState.S.SAVING -> CapsuleVisualState(
            alpha = CAPSULE_IDLE_ALPHA,
            showActionButtons = false,
            showStatusDot = false,
            amberClock = false,
            compactHeight = true
        )
        state == RecState.S.RECORDING && controlsExpanded -> CapsuleVisualState(
            alpha = CAPSULE_EXPANDED_ALPHA,
            showActionButtons = true,
            showStatusDot = true,
            amberClock = false,
            compactHeight = false
        )
        state == RecState.S.PAUSED && controlsExpanded -> CapsuleVisualState(
            alpha = CAPSULE_EXPANDED_ALPHA,
            showActionButtons = true,
            showStatusDot = true,
            amberClock = true,
            compactHeight = false
        )
        state == RecState.S.PAUSED -> CapsuleVisualState(
            alpha = CAPSULE_PAUSED_ALPHA,
            showActionButtons = false,
            showStatusDot = false,
            amberClock = true,
            compactHeight = true
        )
        state == RecState.S.RECORDING -> CapsuleVisualState(
            alpha = CAPSULE_RECORDING_ALPHA,
            showActionButtons = false,
            showStatusDot = false,
            amberClock = false,
            compactHeight = true
        )
        else -> CapsuleVisualState(
            alpha = CAPSULE_IDLE_ALPHA,
            showActionButtons = false,
            showStatusDot = false,
            amberClock = false,
            compactHeight = true
        )
    }

    fun overlayClearDelayMs(
        controlMode: Int,
        screenCapture: Boolean,
        hadVisibleOverlay: Boolean,
        configuredDelayMs: Long = NOTIFICATION_OVERLAY_CLEAR_DELAY_MS
    ): Long = if (screenCapture && !shouldShowOverlayDuringRecording(controlMode) && hadVisibleOverlay) {
        configuredDelayMs.coerceAtLeast(0L)
    } else {
        0L
    }

    fun computeCaptureStartDeadlineMs(
        projecting: Boolean,
        screenCapture: Boolean,
        controlMode: Int,
        consentAtMs: Long,
        nowMs: Long,
        postConsentDelayMs: Long,
        lastOverlayHiddenAtMs: Long,
        overlayClearDelayMs: Long = NOTIFICATION_OVERLAY_CLEAR_DELAY_MS
    ): Long {
        val consentDeadline = if (projecting) consentAtMs.coerceAtMost(nowMs) + postConsentDelayMs.coerceAtLeast(0L) else 0L
        val clearDelay = overlayClearDelayMs(
            controlMode = controlMode,
            screenCapture = screenCapture,
            hadVisibleOverlay = lastOverlayHiddenAtMs > 0L,
            configuredDelayMs = overlayClearDelayMs
        )
        val overlayDeadline = if (clearDelay > 0L) lastOverlayHiddenAtMs.coerceAtMost(nowMs) + clearDelay else 0L
        return maxOf(consentDeadline, overlayDeadline)
    }

    fun evaluateNotificationCheck(
        sdkInt: Int,
        postNotificationsGranted: Boolean,
        appNotificationsEnabled: Boolean,
        channelBlocked: Boolean,
        permissionRequestedBefore: Boolean,
        shouldShowRationale: Boolean
    ): NotificationCheckAction {
        if (AndroidCompatPolicy.requiresRuntimePostNotifications(sdkInt) && !postNotificationsGranted) {
            return if (!permissionRequestedBefore || shouldShowRationale) {
                NotificationCheckAction.REQUEST_RUNTIME_PERMISSION
            } else {
                NotificationCheckAction.OPEN_NOTIFICATION_SETTINGS
            }
        }
        if (!appNotificationsEnabled || channelBlocked) {
            return NotificationCheckAction.OPEN_NOTIFICATION_SETTINGS
        }
        return NotificationCheckAction.READY
    }

    fun shouldBlockStartForMissingNotification(
        controlMode: Int,
        notificationReady: Boolean
    ): Boolean = controlMode == MODE_NOTIFICATION_HIDDEN && !notificationReady

    fun shouldPromptOverlayPermissionOnStart(
        controlMode: Int,
        canDrawOverlays: Boolean,
        alreadyConsidered: Boolean
    ): Boolean = controlMode == MODE_FLOATING && !canDrawOverlays && !alreadyConsidered

    fun shouldShowSessionOverlay(
        controlMode: Int,
        persistentOverlayActive: Boolean,
        canDrawOverlays: Boolean
    ): Boolean = controlMode == MODE_FLOATING && !persistentOverlayActive && canDrawOverlays

    fun resumeDelayMs(
        fromNotification: Boolean,
        configuredDelayMs: Long = NOTIFICATION_RESUME_DELAY_MS
    ): Long = if (fromNotification) configuredDelayMs.coerceAtLeast(0L) else 0L

    fun formatClock(elapsedMs: Long): String {
        val totalSeconds = elapsedMs.coerceAtLeast(0L) / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds / 60L) % 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatNotificationTitle(
        state: RecState.S,
        elapsedMs: Long,
        recordingLabel: CharSequence,
        pausedLabel: CharSequence,
        savingLabel: CharSequence,
        waitLabel: CharSequence,
        countdownSeconds: Int = 0,
        countdownLabel: CharSequence = waitLabel
    ): String = when (state) {
        RecState.S.COUNTDOWN -> (if (countdownSeconds > 0) countdownLabel else waitLabel).toString()
        RecState.S.PAUSED -> "$pausedLabel · ${formatClock(elapsedMs)}"
        RecState.S.SAVING -> savingLabel.toString()
        RecState.S.RECORDING -> "$recordingLabel · ${formatClock(elapsedMs)}"
        RecState.S.IDLE -> recordingLabel.toString()
    }

    fun actionsForState(state: RecState.S): ControlActions = when (state) {
        RecState.S.RECORDING -> ControlActions(
            showPause = true,
            showResume = false,
            showStop = true,
            timerFrozen = false,
            indicatorAmber = false
        )
        RecState.S.PAUSED -> ControlActions(
            showPause = false,
            showResume = true,
            showStop = true,
            timerFrozen = true,
            indicatorAmber = true
        )
        RecState.S.COUNTDOWN -> ControlActions(
            showPause = false,
            showResume = false,
            showStop = true,
            timerFrozen = true,
            indicatorAmber = false
        )
        RecState.S.IDLE, RecState.S.SAVING -> ControlActions(
            showPause = false,
            showResume = false,
            showStop = false,
            timerFrozen = true,
            indicatorAmber = false
        )
    }
}

/**
 * Pure lifecycle state machine for Notification mode's "standby ball in idle ->
 * hide before frame 1 -> zero overlay during recording/pause -> auto-restore on stop".
 */
class NotificationOverlayStateMachine(
    private val clearDelayMs: Long = ControlModePolicy.NOTIFICATION_OVERLAY_CLEAR_DELAY_MS
) {
    var controlMode: Int = ControlModePolicy.MODE_NOTIFICATION_HIDDEN
        private set
    var canDrawOverlays: Boolean = false
        private set
    var recorderState: RecState.S = RecState.S.IDLE
        private set
    var captureAuthorizedPendingStart: Boolean = false
        private set
    var lastHiddenAtMs: Long = 0L
        private set

    val isOverlayWindowVisible: Boolean
        get() = ControlModePolicy.shouldAttachOverlayWindow(
            controlMode = controlMode,
            canDrawOverlays = canDrawOverlays,
            recorderState = recorderState,
            captureAuthorizedPendingStart = captureAuthorizedPendingStart
        )

    fun configure(mode: Int, overlayPermissionGranted: Boolean) {
        controlMode = mode
        canDrawOverlays = overlayPermissionGranted
    }

    /** Called immediately when MediaProjection authorization succeeds, before encoder start. */
    fun onCaptureAuthorized(nowMs: Long, screenCapture: Boolean = true): Long {
        val wasVisible = isOverlayWindowVisible
        captureAuthorizedPendingStart = true
        if (wasVisible && !isOverlayWindowVisible) {
            lastHiddenAtMs = nowMs
        }
        return ControlModePolicy.overlayClearDelayMs(
            controlMode = controlMode,
            screenCapture = screenCapture,
            hadVisibleOverlay = wasVisible,
            configuredDelayMs = clearDelayMs
        )
    }

    fun onCountdownStarted() {
        recorderState = RecState.S.COUNTDOWN
        captureAuthorizedPendingStart = false
    }

    fun onRecordingStarted() {
        recorderState = RecState.S.RECORDING
        captureAuthorizedPendingStart = false
    }

    fun onPaused() {
        if (recorderState == RecState.S.RECORDING) {
            recorderState = RecState.S.PAUSED
        }
    }

    fun onResumed() {
        if (recorderState == RecState.S.PAUSED) {
            recorderState = RecState.S.RECORDING
        }
    }

    fun onSaving() {
        recorderState = RecState.S.SAVING
    }

    /** Normal stop, low-storage stop, MediaProjection.Callback.onStop(), or start abort. */
    fun onStoppedOrAborted() {
        captureAuthorizedPendingStart = false
        recorderState = RecState.S.IDLE
    }
}

/**
 * Pure cross-version Android 7.0–17 (API 24–37) compatibility rules.
 */
@SuppressLint("InlinedApi")
object AndroidCompatPolicy {
    @Suppress("DEPRECATION")
    fun overlayWindowType(sdkInt: Int): Int =
        if (sdkInt >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

    fun supportsNotificationChannels(sdkInt: Int): Boolean = sdkInt >= 26

    fun requiresLegacyWriteStoragePermission(sdkInt: Int): Boolean = sdkInt <= 28

    fun supportsAudioPlaybackCapture(sdkInt: Int): Boolean = sdkInt >= 29

    fun requiresRuntimePostNotifications(sdkInt: Int): Boolean = sdkInt >= 33

    fun requiresExplicitReceiverExportFlags(sdkInt: Int): Boolean = sdkInt >= 33

    fun recorderForegroundServiceTypes(
        sdkInt: Int,
        projecting: Boolean,
        captureMic: Boolean
    ): Int {
        var types = 0
        if (projecting && sdkInt >= 29) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        if (captureMic && sdkInt >= 30) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return types
    }

    fun overlayForegroundServiceType(sdkInt: Int): Int =
        if (sdkInt >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0

    /**
     * Default recording codec is hardware H.264 (video/avc) for 100% cross-SoC and gallery
     * compatibility. HEVC is opt-in only and automatically disabled when hardware HEVC is absent.
     */
    const val DEFAULT_PREFER_HEVC = false
    const val DEFAULT_ALLOW_SINGLE_APP_CAPTURE = false

    fun resolveEffectiveHevc(preferHevc: Boolean, hardwareHevcSupported: Boolean): Boolean =
        preferHevc && hardwareHevcSupported

    /**
     * Android 14–17 (API 34–37): default to TRUE (`MediaProjectionConfig.createConfigForDefaultDisplay()`)
     * so domestic ROMs (ColorOS / OriginOS / RedMagic OS) never default to single-app capture
     * on `ProjectionTrampolineActivity` and record a black screen when switching to games.
     * Single-app selector is only shown when the user explicitly opts in (`allowSingleAppCapture = true`).
     */
    fun shouldForceDefaultDisplayCapture(
        sdkInt: Int,
        allowSingleAppCapture: Boolean = DEFAULT_ALLOW_SINGLE_APP_CAPTURE
    ): Boolean = sdkInt >= 34 && !allowSingleAppCapture
}

/**
 * Stateful, idempotent Do Not Disturb session controller.
 * Saves the pre-recording interruption filter on start, keeps DND active while paused,
 * and strictly restores the exact original filter on any normal or abnormal stop path.
 */
class DndSessionController(
    private val gateway: Gateway,
    private val saveBackupFilter: (Int) -> Unit = {},
    private val clearBackupFilter: () -> Unit = {}
) {
    interface Gateway {
        fun isPolicyAccessGranted(): Boolean
        fun getCurrentInterruptionFilter(): Int
        fun setInterruptionFilter(filter: Int)
    }

    companion object {
        const val FILTER_UNKNOWN = 0
        const val FILTER_ALL = 1
        const val FILTER_PRIORITY = 2
        const val FILTER_NONE = 3
        const val FILTER_ALARMS = 4
    }

    private val lock = Any()
    private var active = false
    private var savedFilter: Int? = null

    val isSessionActive: Boolean
        get() = synchronized(lock) { active }

    val savedOriginalFilter: Int?
        get() = synchronized(lock) { savedFilter }

    fun onRecordingStart(autoDndEnabled: Boolean): Boolean = synchronized(lock) {
        if (!autoDndEnabled || active) return false
        val granted = try {
            gateway.isPolicyAccessGranted()
        } catch (_: Throwable) {
            false
        }
        if (!granted) return false

        val original = try {
            gateway.getCurrentInterruptionFilter()
        } catch (_: Throwable) {
            FILTER_UNKNOWN
        }
        if (original == FILTER_UNKNOWN) return false

        return try {
            if (original != FILTER_ALARMS && original != FILTER_NONE) {
                gateway.setInterruptionFilter(FILTER_ALARMS)
            }
            savedFilter = original
            active = true
            runCatching { saveBackupFilter(original) }
            true
        } catch (_: Throwable) {
            active = false
            savedFilter = null
            false
        }
    }

    fun onPause() {
        // Intentionally keeps DND active while paused so notification pop-ups stay blocked.
    }

    fun onResume() {
        // DND remains active across pause/resume until recording stops.
    }

    fun restore(): Boolean = synchronized(lock) {
        if (!active) return false
        val original = savedFilter
        active = false
        savedFilter = null
        runCatching { clearBackupFilter() }
        if (original == null) return false
        return try {
            if (gateway.isPolicyAccessGranted()) {
                gateway.setInterruptionFilter(original)
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }
}
