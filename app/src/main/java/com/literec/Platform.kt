package com.literec

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings

internal object Platform {
    val playbackCapture get() = AndroidCompatPolicy.supportsAudioPlaybackCapture(Build.VERSION.SDK_INT)
    val legacyStorage get() = AndroidCompatPolicy.requiresLegacyWriteStoragePermission(Build.VERSION.SDK_INT)

    fun granted(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun notificationsMissing(context: Context): Boolean =
        AndroidCompatPolicy.requiresRuntimePostNotifications(Build.VERSION.SDK_INT) &&
            !granted(context, Manifest.permission.POST_NOTIFICATIONS)

    fun areAppNotificationsEnabled(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() != false

    fun ensureRecordingControlChannel(
        context: Context,
        name: CharSequence = context.getText(R.string.settings_control_mode)
    ) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            runCatching { nm.deleteNotificationChannel(ControlModePolicy.LEGACY_RECORDING_CHANNEL_ID) }
            val channel = NotificationChannel(
                ControlModePolicy.RECORDING_CONTROL_CHANNEL_ID,
                name,
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }
    }

    fun isRecordingChannelBlocked(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        ensureRecordingControlChannel(context)
        val channel = nm.getNotificationChannel(ControlModePolicy.RECORDING_CONTROL_CHANNEL_ID) ?: return false
        if (channel.importance == NotificationManager.IMPORTANCE_NONE) return true
        if (Build.VERSION.SDK_INT >= 28) {
            val groupId = channel.group
            if (!groupId.isNullOrEmpty() && nm.getNotificationChannelGroup(groupId)?.isBlocked == true) {
                return true
            }
        }
        return false
    }

    fun isNotificationControlReady(context: Context): Boolean =
        !notificationsMissing(context) &&
            areAppNotificationsEnabled(context) &&
            !isRecordingChannelBlocked(context)

    fun evaluateNotificationControl(
        activity: Activity,
        prefs: Prefs
    ): ControlModePolicy.NotificationCheckAction {
        val rationale = Build.VERSION.SDK_INT >= 33 &&
            activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        return ControlModePolicy.evaluateNotificationCheck(
            sdkInt = Build.VERSION.SDK_INT,
            postNotificationsGranted = !notificationsMissing(activity),
            appNotificationsEnabled = areAppNotificationsEnabled(activity),
            channelBlocked = isRecordingChannelBlocked(activity),
            permissionRequestedBefore = prefs.notificationPermissionRequested,
            shouldShowRationale = rationale
        )
    }

    fun showNotificationRequiredDialog(
        activity: Activity,
        onSettingsOpened: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ): AlertDialog = AlertDialog.Builder(activity)
        .setTitle(R.string.compat_notify_required_title)
        .setMessage(R.string.compat_notify_required_hint)
        .setPositiveButton(R.string.compat_system_settings) { _, _ ->
            openSettings(activity, Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            onSettingsOpened?.invoke()
        }
        .setNegativeButton(android.R.string.cancel) { _, _ -> onCancel?.invoke() }
        .setOnCancelListener { onCancel?.invoke() }
        .show()

    fun startForegroundService(context: Context, intent: Intent): ComponentName? =
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)

    fun promote(service: Service, id: Int, notification: Notification, types: Int) {
        if (Build.VERSION.SDK_INT >= 29 && types != 0) service.startForeground(id, notification, types)
        else service.startForeground(id, notification)
    }

    fun lowPriorityChannel(context: Context, id: String, name: CharSequence) {
        if (Build.VERSION.SDK_INT >= 26) {
            context.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(id, name, NotificationManager.IMPORTANCE_LOW))
        }
    }

    @Suppress("DEPRECATION")
    fun notification(context: Context, channel: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, channel)
        else Notification.Builder(context).setPriority(Notification.PRIORITY_LOW)

    @Suppress("DEPRECATION")
    fun recordingControlNotification(context: Context): Notification.Builder {
        ensureRecordingControlChannel(context)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(context, ControlModePolicy.RECORDING_CONTROL_CHANNEL_ID)
        } else {
            Notification.Builder(context)
        }
        builder.setPriority(Notification.PRIORITY_HIGH)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder
    }

    fun packageUri(context: Context): Uri = Uri.fromParts("package", context.packageName, null)

    fun openSettings(activity: Activity, action: String = Settings.ACTION_APPLICATION_DETAILS_SETTINGS): Boolean {
        val intent = Intent(action)
        if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS || action == Settings.ACTION_MANAGE_OVERLAY_PERMISSION) {
            intent.data = packageUri(activity)
        }
        if (action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) {
            if (Build.VERSION.SDK_INT >= 26) {
                intent.putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
            } else {
                intent.putExtra("app_package", activity.packageName)
                intent.putExtra("app_uid", activity.applicationInfo.uid)
            }
        }
        return try {
            activity.startActivity(intent)
            true
        } catch (_: RuntimeException) {
            if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                Ui.toast(activity, activity.getString(R.string.compat_settings_unavailable))
                false
            } else openSettings(activity)
        }
    }
}
