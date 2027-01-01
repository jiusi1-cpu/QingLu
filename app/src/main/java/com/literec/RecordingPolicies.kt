package com.literec

/**
 * Pure decision policies for seamless auto-splitting, low-storage protection,
 * recording control modes (floating capsule vs notification-only), and DND save/restore.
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
    const val NOTIFICATION_RESUME_DELAY_MS = 350L
    const val CAPSULE_AUTO_COLLAPSE_MS = 3_000L
    const val RECORDING_CONTROL_CHANNEL_ID = "recording_control_v2"
    const val LEGACY_RECORDING_CHANNEL_ID = "rec"

    enum class NotificationCheckAction {
        READY,
        REQUEST_RUNTIME_PERMISSION,
        OPEN_NOTIFICATION_SETTINGS
    }

    data class ModeSwitchDirective(
        val enablePersistentOverlay: Boolean,
        val stopAllOverlays: Boolean,
        val promptOverlayPermission: Boolean,
        val checkNotificationPermission: Boolean
    )

    data class ControlActions(
        val showPause: Boolean,
        val showResume: Boolean,
        val showStop: Boolean,
        val timerFrozen: Boolean,
        val indicatorAmber: Boolean
    )

    fun isFloatingAllowed(controlMode: Int): Boolean =
        controlMode != MODE_NOTIFICATION_HIDDEN

    fun resolveModeSelection(
        controlMode: Int,
        canDrawOverlays: Boolean,
        fromUser: Boolean
    ): ModeSwitchDirective = if (controlMode == MODE_NOTIFICATION_HIDDEN) {
        ModeSwitchDirective(
            enablePersistentOverlay = false,
            stopAllOverlays = true,
            promptOverlayPermission = false,
            checkNotificationPermission = fromUser
        )
    } else if (canDrawOverlays) {
        ModeSwitchDirective(
            enablePersistentOverlay = true,
            stopAllOverlays = false,
            promptOverlayPermission = false,
            checkNotificationPermission = false
        )
    } else {
        ModeSwitchDirective(
            enablePersistentOverlay = false,
            stopAllOverlays = true,
            promptOverlayPermission = fromUser,
            checkNotificationPermission = false
        )
    }

    fun evaluateNotificationCheck(
        sdkInt: Int,
        postNotificationsGranted: Boolean,
        appNotificationsEnabled: Boolean,
        channelBlocked: Boolean,
        permissionRequestedBefore: Boolean,
        shouldShowRationale: Boolean
    ): NotificationCheckAction {
        if (sdkInt >= 33 && !postNotificationsGranted) {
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
