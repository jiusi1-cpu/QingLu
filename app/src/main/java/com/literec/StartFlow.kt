package com.literec

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import java.util.UUID

/** A single consent request owned by the visible, transparent launcher. */
class StartFlow(
    private val activity: Activity,
    private val prefs: Prefs,
    savedState: Bundle? = null,
    private val skipCountdown: Boolean = false,
    private val onFinished: (Boolean) -> Unit
) {
    private companion object {
        const val PERMISSION_REQUEST = 41
        const val PROJECTION_REQUEST = 42
        const val STATE = "captureFlow"
        const val EXPLAIN = 1
        const val DENIED = 2
    }

    private var screen = savedState?.getBundle(STATE)?.getBoolean("screen") ?: prefs.screen
    private var systemAudio = Platform.playbackCapture &&
        (savedState?.getBundle(STATE)?.getBoolean("system") ?: prefs.sys)
    private var microphone = savedState?.getBundle(STATE)?.getBoolean("mic") ?: prefs.mic
    private var ownsRequest = savedState?.getBundle(STATE)?.getBoolean("owns") == true
    private val owner = savedState?.getBundle(STATE)?.getString("owner") ?: UUID.randomUUID().toString()
    private var dialog = savedState?.getBundle(STATE)?.getInt("dialog") ?: 0
    private var resumed = false
    private var pendingCommand: Intent? = null
    private var prompt: AlertDialog? = null

    fun waitingForRecorder(): Boolean = RecState.ownsConsent(owner)

    fun expireHandoff() {
        if (waitingForRecorder()) fail(R.string.glass_projection_launch_failed)
    }

    fun restoreUi(savedState: Bundle) {
        if (!ownsRequest) {
            onFinished(false)
            return
        }
        when {
            dialog == EXPLAIN -> explainPermissions()
            dialog == DENIED -> handleRequiredPermissions()
            savedState.getBundle(STATE)?.getBoolean("dispatchPending") == true -> openConsent()
        }
    }

    init {
        if (ownsRequest && !RecState.ownsConsent(owner)) ownsRequest = RecState.claimConsent(owner)
    }

    fun begin(screen: Boolean, sys: Boolean, mic: Boolean) {
        val captureAudio = Platform.playbackCapture && sys
        if (!(screen || captureAudio || mic)) {
            Ui.toast(activity, R.string.rec_sources_missing)
            onFinished(false)
            return
        }
        if (!RecState.claimConsent(owner)) {
            onFinished(false)
            return
        }
        ownsRequest = true
        this.screen = screen
        systemAudio = captureAudio
        microphone = mic
        prefs.screen = screen
        prefs.sys = captureAudio
        prefs.mic = mic
        explainPermissions()
    }

    private fun explainPermissions() {
        val required = missingRequired()
        val notifyReady = Platform.isNotificationControlReady(activity)
        val notifyRequired = ControlModePolicy.shouldBlockStartForMissingNotification(
            prefs.controlMode,
            notifyReady
        )
        if (notifyRequired && required.isEmpty() &&
            Platform.evaluateNotificationControl(activity, prefs) ==
                ControlModePolicy.NotificationCheckAction.OPEN_NOTIFICATION_SETTINGS
        ) {
            dialog = DENIED
            prompt = Platform.showNotificationRequiredDialog(
                activity,
                onSettingsOpened = ::cancel,
                onCancel = ::cancel
            )
            return
        }
        val notify = if (notifyRequired) {
            Platform.notificationsMissing(activity)
        } else {
            Platform.notificationsMissing(activity) && !prefs.notificationsConsidered
        }
        val overlayPrompt = screen && ControlModePolicy.shouldPromptOverlayPermissionOnStart(
            controlMode = prefs.controlMode,
            canDrawOverlays = Settings.canDrawOverlays(activity),
            alreadyConsidered = prefs.overlayConsidered
        )
        if (required.isEmpty() && !notify && !notifyRequired && !overlayPrompt) {
            openConsent()
            return
        }
        if (required.isEmpty() && !notify && !notifyRequired && overlayPrompt) {
            dialog = EXPLAIN
            prompt = AlertDialog.Builder(activity)
                .setTitle(R.string.glass_overlay_setting)
                .setMessage(R.string.compat_overlay_optional_hint)
                .setPositiveButton(R.string.compat_system_settings) { _, _ ->
                    prefs.overlayConsidered = true
                    Platform.openSettings(activity, Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                    cancel()
                }
                .setNegativeButton(R.string.compat_continue) { _, _ ->
                    prefs.overlayConsidered = true
                    openConsent()
                }
                .setOnCancelListener { cancel() }
                .show()
            return
        }
        val needed = if (notify) required + Manifest.permission.POST_NOTIFICATIONS else required
        val messages = needed.map {
            when (it) {
                Manifest.permission.RECORD_AUDIO -> R.string.compat_audio_hint
                Manifest.permission.WRITE_EXTERNAL_STORAGE -> R.string.compat_storage_required
                else -> if (notifyRequired) R.string.compat_notify_required_hint else R.string.compat_notify_hint
            }
        }
        val canContinueWithoutGrant = required.isEmpty() && !notifyRequired
        dialog = EXPLAIN
        prompt = AlertDialog.Builder(activity)
            .setTitle(if (notifyRequired && required.isEmpty()) R.string.compat_notify_required_title else R.string.compat_permissions)
            .setMessage(messages.joinToString("\n\n") { activity.getString(it) })
            .setPositiveButton(R.string.compat_allow) { _, _ ->
                if (notify) {
                    prefs.notificationsConsidered = true
                    prefs.notificationPermissionRequested = true
                }
                dialog = 0
                try { activity.requestPermissions(needed.toTypedArray(), PERMISSION_REQUEST) }
                catch (_: RuntimeException) { fail(R.string.glass_projection_launch_failed) }
            }
            .setNeutralButton(R.string.compat_system_settings) { _, _ ->
                if (notify) prefs.notificationsConsidered = true
                if (required.isEmpty()) {
                    Platform.openSettings(activity, Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                } else Platform.openSettings(activity)
                cancel()
            }
            .setNegativeButton(if (canContinueWithoutGrant) R.string.compat_continue else android.R.string.cancel) { _, _ ->
                if (canContinueWithoutGrant) {
                    if (notify) prefs.notificationsConsidered = true
                    openConsent()
                } else cancel()
            }
            .setOnCancelListener { cancel() }
            .show()
    }

    private fun missingRequired(): List<String> = buildList {
        if ((systemAudio || microphone) && !Platform.granted(activity, Manifest.permission.RECORD_AUDIO)) {
            add(Manifest.permission.RECORD_AUDIO)
        }
        if (Platform.legacyStorage && !Platform.granted(activity, Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    fun onPermissionsResult(code: Int): Boolean {
        if (code != PERMISSION_REQUEST) return false
        if (!ownsRequest) return true
        handleRequiredPermissions()
        return true
    }

    private fun handleRequiredPermissions() {
        val missing = missingRequired()
        val notifyBlocked = ControlModePolicy.shouldBlockStartForMissingNotification(
            prefs.controlMode,
            Platform.isNotificationControlReady(activity)
        )
        if (missing.isEmpty() && !notifyBlocked) {
            openConsent()
            return
        }
        dialog = DENIED
        if (missing.isEmpty() && notifyBlocked) {
            prompt = Platform.showNotificationRequiredDialog(
                activity,
                onSettingsOpened = ::cancel,
                onCancel = ::cancel
            )
            return
        }
        val reason = if (Manifest.permission.RECORD_AUDIO in missing) R.string.compat_audio_hint
            else R.string.compat_storage_required
        prompt = AlertDialog.Builder(activity)
            .setTitle(R.string.compat_permissions)
            .setMessage(reason)
            .setPositiveButton(R.string.compat_system_settings) { _, _ ->
                Platform.openSettings(activity)
                cancel()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancel() }
            .setOnCancelListener { cancel() }
            .show()
    }

    @Suppress("DEPRECATION")
    private fun openConsent() {
        dialog = 0
        if (!screen && !systemAudio) {
            launchRecorder(0, null)
            return
        }
        try {
            val manager = activity.getSystemService(MediaProjectionManager::class.java)
            val intent = if (Build.VERSION.SDK_INT >= 34 &&
                AndroidCompatPolicy.shouldForceDefaultDisplayCapture(
                    Build.VERSION.SDK_INT,
                    prefs.allowSingleAppCapture
                )
            ) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                manager.createScreenCaptureIntent()
            }
            activity.startActivityForResult(intent, PROJECTION_REQUEST)
        } catch (_: RuntimeException) {
            fail(R.string.glass_projection_launch_failed)
        }
    }

    fun onActivityResult(request: Int, result: Int, data: Intent?): Boolean {
        if (request != PROJECTION_REQUEST) return false
        if (!ownsRequest) return true
        if (result == Activity.RESULT_OK && data != null) {
            if (screen && !ControlModePolicy.shouldShowOverlayDuringRecording(prefs.controlMode)) {
                RecState.captureAuthorizedPendingStart = true
                FloatingOverlayService.hideWindowImmediately()
            }
            launchRecorder(result, data)
        } else {
            fail(R.string.glass_projection_denied)
        }
        return true
    }

    private fun launchRecorder(result: Int, data: Intent?) {
        val command = Intent(activity, RecorderService::class.java)
            .setAction(RecorderService.ACTION_START)
            .putExtra(RecorderService.X_CONSENT_OWNER, owner)
            .putExtra(RecorderService.X_SCREEN, screen)
            .putExtra(RecorderService.X_SYS, systemAudio)
            .putExtra(RecorderService.X_MIC, microphone)
            .putExtra(RecorderService.X_CODE, result)
            .putExtra(RecorderService.X_SKIP_COUNTDOWN, skipCountdown)
        if (data != null) {
            command.putExtra(RecorderService.X_DATA, data)
            command.putExtra(RecorderService.X_CONSENT_AT, SystemClock.elapsedRealtime())
        }

        pendingCommand = command
        dispatch()
    }

    fun setResumed(visible: Boolean) {
        resumed = visible
        dispatch()
    }

    fun onFocusGained() {
        dispatch()
    }

    private fun dispatch() {
        if (!resumed || activity.isFinishing) return
        if (Build.VERSION.SDK_INT >= 34 && microphone && !activity.hasWindowFocus()) return
        val command = pendingCommand ?: return
        pendingCommand = null
        val notifyBlocked = ControlModePolicy.shouldBlockStartForMissingNotification(
            prefs.controlMode,
            Platform.isNotificationControlReady(activity)
        )
        if (missingRequired().isNotEmpty() || notifyBlocked) {
            handleRequiredPermissions()
            return
        }
        // The launcher remains visible until the service handles the ticket. A rejected
        // ticket may stop before promotion without triggering the foreground-start timeout.
        val accepted = try { activity.startService(command) != null }
            catch (_: RuntimeException) { false }
        if (accepted) {
            // The service releases the request latch after it handles this start command.
            ownsRequest = false
            onFinished(true)
        } else fail(R.string.glass_projection_launch_failed)
    }

    fun saveState(state: Bundle) {
        state.putBundle(STATE, Bundle().apply {
            putBoolean("screen", screen)
            putBoolean("system", systemAudio)
            putBoolean("mic", microphone)
            putBoolean("owns", ownsRequest)
            putString("owner", owner)
            putBoolean("dispatchPending", pendingCommand != null)
            putInt("dialog", dialog)
        })
    }

    fun dispose(changingConfigurations: Boolean) {
        pendingCommand = null
        prompt?.dismiss()
        prompt = null
        if (!changingConfigurations && ownsRequest) {
            ownsRequest = false
            RecState.captureAuthorizedPendingStart = false
            RecState.releaseConsent(owner)
            FloatingOverlayService.restoreStandbyIfEligible(activity)
        }
    }

    private fun fail(message: Int) {
        Ui.toast(activity, activity.getString(message))
        cancel()
    }

    private fun cancel() {
        dialog = 0
        pendingCommand = null
        ownsRequest = false
        RecState.captureAuthorizedPendingStart = false
        RecState.releaseConsent(owner)
        FloatingOverlayService.restoreStandbyIfEligible(activity)
        onFinished(false)
    }
}
