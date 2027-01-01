package com.literec

import android.annotation.SuppressLint
import android.content.pm.ServiceInfo
import android.view.WindowManager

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
     * Android 14–17 (API 34–37): default to false so createScreenCaptureIntent() presents
     * the native "Record a single app / Record entire screen" selector unless the user
     * explicitly opted into full-screen-only in Settings.
     */
    fun shouldForceDefaultDisplayCapture(
        sdkInt: Int,
        fullScreenOnlyOptIn: Boolean = false
    ): Boolean = sdkInt >= 34 && fullScreenOnlyOptIn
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
