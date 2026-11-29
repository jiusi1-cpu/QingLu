package com.literec

import android.Manifest
import android.app.Activity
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
    val playbackCapture get() = Build.VERSION.SDK_INT >= 29
    val legacyStorage get() = Build.VERSION.SDK_INT <= 28

    fun granted(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun notificationsMissing(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 33 && !granted(context, Manifest.permission.POST_NOTIFICATIONS)

    fun startForegroundService(context: Context, intent: Intent): ComponentName? =
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)

    fun promote(service: Service, id: Int, notification: Notification, types: Int) {
        if (Build.VERSION.SDK_INT >= 29) service.startForeground(id, notification, types)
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

    fun packageUri(context: Context): Uri = Uri.fromParts("package", context.packageName, null)

    fun openSettings(activity: Activity, action: String = Settings.ACTION_APPLICATION_DETAILS_SETTINGS): Boolean {
        val intent = Intent(action)
        if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS || action == Settings.ACTION_MANAGE_OVERLAY_PERMISSION) {
            intent.data = packageUri(activity)
        }
        if (Build.VERSION.SDK_INT >= 26 && action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) {
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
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
