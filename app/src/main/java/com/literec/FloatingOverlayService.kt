package com.literec

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.LocaleList
import android.os.SystemClock
import android.provider.Settings
import android.util.Log

/** Owns the window. RecorderService owns the projection, codecs, and output. */
class FloatingOverlayService : Service() {
    companion object {
        private const val CHANNEL = "floating_controls"
        private const val NOTIFICATION_ID = 3
        @Volatile var isRunning = false
            private set
        @Volatile private var activeInstance: FloatingOverlayService? = null

        fun enable(context: Context): Boolean {
            val prefs = Prefs(context)
            if (!ControlModePolicy.isFloatingAllowed(prefs.controlMode) || !Settings.canDrawOverlays(context)) {
                disable(context)
                return false
            }
            prefs.persistentOverlay = true
            return try {
                if (Platform.startForegroundService(context, Intent(context, FloatingOverlayService::class.java)) == null) {
                    throw IllegalStateException("Floating overlay service is unavailable")
                }
                isRunning = true
                RecState.post()
                true
            } catch (_: RuntimeException) {
                prefs.persistentOverlay = false
                isRunning = false
                RecState.post()
                false
            }
        }

        fun disable(context: Context) {
            Prefs(context).persistentOverlay = false
            isRunning = false
            activeInstance?.shutdownImmediately()
            runCatching { context.stopService(Intent(context, FloatingOverlayService::class.java)) }
            RecState.post()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var notifications: NotificationManager
    private var notificationLocales: LocaleList? = null
    private var appOps: AppOpsManager? = null
    private var panel: FloatingOverlayPanel? = null
    private var lastRequest = -1000L
    private var foreground = false
    private var notifiedBusy = false
    private var recoveryAttempted = false
    private val listener = Runnable { refresh() }
    private val permissionListener = AppOpsManager.OnOpChangedListener { op, pkg ->
        if (op == AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW && pkg == packageName) {
            main.post {
                if (!Settings.canDrawOverlays(this)) {
                    prefs.persistentOverlay = false
                    RecState.post()
                    stopSelf()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        prefs = Prefs(this)
        notifications = getSystemService(NotificationManager::class.java)
        updateChannel()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (resources.configuration.locales == notificationLocales) return
        updateChannel()
        panel?.updateLanguage()
        if (foreground) notifications.notify(NOTIFICATION_ID, notification(notifiedBusy))
    }

    private fun updateChannel() {
        notificationLocales = resources.configuration.locales
        Platform.lowPriorityChannel(this, CHANNEL, getText(R.string.glass_overlay_notification))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (!foreground) {
                val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                else 0
                notifiedBusy = RecState.s != RecState.S.IDLE
                Platform.promote(this, NOTIFICATION_ID, notification(notifiedBusy), type)
                foreground = true
            }
            if (!ControlModePolicy.isFloatingAllowed(prefs.controlMode) || !Settings.canDrawOverlays(this)) {
                prefs.persistentOverlay = false
                isRunning = false
                panel?.dismiss()
                panel = null
                RecState.post()
                stopSelf(startId)
                return START_NOT_STICKY
            }
            prefs.persistentOverlay = true
            isRunning = true
            if (panel == null) {
                showPanel()
            }
            if (appOps == null) {
                RecState.listeners.add(listener)
                appOps = getSystemService(AppOpsManager::class.java).also {
                    it.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, permissionListener)
                }
            }
        } catch (e: RuntimeException) {
            Log.w("LiteRec", "Could not start the floating controls", e)
            prefs.persistentOverlay = false
            isRunning = false
            RecState.post()
            Ui.toast(this, getString(R.string.glass_overlay_start_failed))
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun showPanel() {
        val dock = FloatingOverlayPanel(
            this,
            prefs,
            ::requestProjection,
            {
                send(
                    if (RecState.s == RecState.S.PAUSED) RecorderService.ACTION_RESUME
                    else RecorderService.ACTION_PAUSE
                )
            },
            { send(RecorderService.ACTION_STOP) },
            {
                prefs.controlMode = ControlModePolicy.MODE_NOTIFICATION_HIDDEN
                disable(this)
            },
            ::recoverPanel
        )
        panel = dock
        dock.show()
    }

    private fun recoverPanel() {
        panel = null
        if (recoveryAttempted) {
            disable(this)
            return
        }
        recoveryAttempted = true
        main.postDelayed({
            if (panel != null || !ControlModePolicy.isFloatingAllowed(prefs.controlMode)) return@postDelayed
            if (!Settings.canDrawOverlays(this)) {
                disable(this)
                return@postDelayed
            }
            try { showPanel() } catch (e: RuntimeException) {
                Log.w("LiteRec", "Could not restore floating controls", e)
                disable(this)
            }
        }, 150L)
    }

    private fun requestProjection() {
        if (RecState.s != RecState.S.IDLE || RecState.consentInFlight || !Settings.canDrawOverlays(this)) return
        val now = SystemClock.uptimeMillis()
        if (now - lastRequest < 800L) return
        lastRequest = now
        try {
            startActivity(ProjectionTrampolineActivity.intent(this))
        } catch (e: RuntimeException) {
            Log.w("LiteRec", "Could not request screen capture from the overlay", e)
            Ui.toast(this, getString(R.string.glass_projection_launch_failed))
        }
    }

    private fun send(action: String): Boolean {
        if (RecState.s == RecState.S.IDLE || RecState.s == RecState.S.SAVING) return false
        return try {
            startService(Intent(this, RecorderService::class.java).setAction(action)) != null
        } catch (e: RuntimeException) {
            Log.w("LiteRec", "Recorder command could not be delivered", e)
            false
        }
    }

    private fun refresh() {
        if (!ControlModePolicy.isFloatingAllowed(prefs.controlMode)) {
            disable(this)
            return
        }
        panel?.render()
        val busy = RecState.s != RecState.S.IDLE
        if (foreground && busy != notifiedBusy) {
            notifiedBusy = busy
            notifications.notify(NOTIFICATION_ID, notification(busy))
        }
    }

    private fun notification(busy: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 30,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val status = if (busy) R.string.glass_overlay_running_notification else R.string.glass_overlay_ready_notification
        return Platform.notification(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(getString(R.string.glass_overlay_notification))
            .setContentText(getString(status))
            .setContentIntent(open)
            .setShowWhen(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun shutdownImmediately() {
        isRunning = false
        main.removeCallbacksAndMessages(null)
        panel?.dismiss()
        panel = null
        if (foreground) {
            foreground = false
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        }
        runCatching { stopSelf() }
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        isRunning = false
        RecState.listeners.remove(listener)
        appOps?.stopWatchingMode(permissionListener)
        main.removeCallbacksAndMessages(null)
        panel?.dismiss()
        panel = null
        if (foreground) {
            foreground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        super.onDestroy()
    }
}
