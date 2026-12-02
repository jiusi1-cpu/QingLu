package com.literec

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Debug
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.LocaleList
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.literec.START"
        const val ACTION_STOP = "com.literec.STOP"
        const val ACTION_PAUSE = "com.literec.PAUSE"
        const val ACTION_RESUME = "com.literec.RESUME"
        const val ACTION_MARK = "com.literec.MARK"
        const val X_SCREEN = "screen"
        const val X_SYS = "sys"
        const val X_MIC = "mic"
        const val X_CODE = "code"
        const val X_CONSENT_OWNER = "consent_owner"
        const val X_DATA = "data"
        const val X_CONSENT_AT = "consent_at"
        const val X_SKIP_COUNTDOWN = "skip_countdown"
        private const val CH_REC = "rec"
        private const val ID_REC = 1
        private const val POST_CONSENT_DELAY_MS = 400L
        private const val MIN_FREE = 60L * 1024 * 1024
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private var notificationLocales: LocaleList? = null
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var engine: Engine? = null
    private var output: Output? = null
    private var lastStartId = 0
    private var destroyed = false
    private val highlightTimes = ArrayList<Long>()
    internal class CaptureStart(val perf: RecordingPerf?) {
        val wake = CountDownLatch(1)
        var firstPrimarySample = false
        private var announced = false

        fun claimRecording(): Boolean {
            if (!firstPrimarySample || wake.count == 0L || announced) return false
            announced = true
            return true
        }
    }

    @Volatile private var activeStart: CaptureStart? = null
    private var srcScreen = false
    private var srcSys = false
    private var srcMic = false
    private var safetyReceiver: BroadcastReceiver? = null
    private val storageCheck = object : Runnable {
        override fun run() {
            if (RecState.s != RecState.S.RECORDING && RecState.s != RecState.S.PAUSED) return
            try {
                val free = output?.stagingFreeBytes()
                    ?: StatFs(Environment.getExternalStorageDirectory().path).availableBytes
                if (free < MIN_FREE) {
                    Log.w("LiteRec", "Finalizing because storage is almost full")
                    stopRecording()
                    return
                }
            } catch (_: Exception) { }
            main.postDelayed(this, 5000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        updateChannel()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (resources.configuration.locales == notificationLocales) return
        updateChannel()
        if (RecState.s != RecState.S.IDLE) notifyRec()
    }

    private fun updateChannel() {
        notificationLocales = resources.configuration.locales
        Platform.lowPriorityChannel(this, CH_REC, getText(R.string.rec_status_recording))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_START -> {
                val owner = intent.getStringExtra(X_CONSENT_OWNER)
                if (owner != null && RecState.ownsConsent(owner)) {
                    try { start(intent) } finally { RecState.releaseConsent(owner) }
                } else if (RecState.s == RecState.S.IDLE) {
                    stopSelf(startId)
                }
            }
            ACTION_STOP -> stopRecording()
            ACTION_PAUSE -> pause(true)
            ACTION_RESUME -> pause(false)
            ACTION_MARK -> markHighlight()
            else -> Unit
        }
        if (intent?.action != ACTION_START && RecState.s == RecState.S.IDLE) stopSelf(startId)
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------ start

    @Suppress("DEPRECATION")
    private fun start(i: Intent) {
        if (RecState.s != RecState.S.IDLE) return
        srcScreen = i.getBooleanExtra(X_SCREEN, false)
        srcSys = Platform.playbackCapture && i.getBooleanExtra(X_SYS, false)
        srcMic = i.getBooleanExtra(X_MIC, false)
        val projecting = srcScreen || srcSys
        val result = i.getIntExtra(X_CODE, 0)
        val data = try {
            val token = if (!projecting) null
                else if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(X_DATA, Intent::class.java)
                else i.getParcelableExtra<Intent>(X_DATA)
            i.removeExtra(X_DATA)
            token
        } catch (e: RuntimeException) {
            Log.w("QingLu", "Unable to read capture consent", e)
            abort(getString(R.string.rec_projection_failed))
            return
        }
        if (projecting && (result != Activity.RESULT_OK || data == null)) {
            abort(getString(R.string.glass_projection_denied))
            return
        }
        if ((srcMic || srcSys) && !Platform.granted(this, Manifest.permission.RECORD_AUDIO)) {
            abort(getString(R.string.glass_audio_permission))
            return
        }
        if (Platform.legacyStorage && !Platform.granted(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            abort(getString(R.string.compat_storage_required))
            return
        }
        if (!(projecting || srcMic)) {
            cleanup()
            return
        }

        var types = 0
        if (projecting) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (srcMic && Build.VERSION.SDK_INT >= 30) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try {
            Platform.promote(this, ID_REC, recNotification(), types)
        } catch (e: Exception) {
            Log.w("QingLu", "Could not promote the recorder to foreground", e)
            abort(getString(R.string.rec_start_failed))
            return
        }
        val session = CaptureStart(if (BuildConfig.DEBUG) RecordingPerf() else null)
        session.perf?.mark(RecordingPerf.Phase.START_REQUESTED)
        activeStart = session
        if (projecting && data != null) {
            try {
                val p = checkNotNull(getSystemService(MediaProjectionManager::class.java).getMediaProjection(result, data)) {
                    getString(R.string.glass_projection_denied)
                }
                projection = p
                val callback = object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (activeStart === session && projection === p) stopRecording()
                    }

                    override fun onCapturedContentResize(width: Int, height: Int) {
                        if (Build.VERSION.SDK_INT >= 34 && activeStart === session && projection === p &&
                            width > 0 && height > 0) {
                            // Android fits resized content into the fixed codec surface and MP4 track.
                            session.perf?.noteCaptureSize(width, height)
                        }
                    }
                }
                projectionCallback = callback
                p.registerCallback(callback, main)
            } catch (e: Exception) {
                Log.w("QingLu", "MediaProjection acquisition failed", e)
                abort(getString(R.string.rec_projection_failed))
                return
            }
        }

        highlightTimes.clear()
        RecState.highlightCount = 0
        RecState.videoProfile = null
        val n = if (i.getBooleanExtra(X_SKIP_COUNTDOWN, false)) 0 else prefs.countdown
        val now = SystemClock.elapsedRealtime()
        val notBefore = if (srcScreen || srcSys)
            i.getLongExtra(X_CONSENT_AT, now).coerceAtMost(now) + POST_CONSENT_DELAY_MS
        else 0L
        RecState.countdown = n
        RecState.s = RecState.S.COUNTDOWN
        RecState.post()
        notifyRec()
        registerSafetyReceiver()
        val capture = projection
        Thread({ begin(n, notBefore, session, capture) }, "rec-start").start()
    }

    private fun begin(n: Int, notBefore: Long, session: CaptureStart, capture: MediaProjection?) {
        val wake = session.wake
        var prepared: Output? = null
        try {
            var left = n
            while (left > 0 && wake.count != 0L) {
                if (wake.await(1L, TimeUnit.SECONDS)) throw CancellationException()
                val count = --left
                main.post {
                    if (activeStart !== session || wake.count == 0L) return@post
                    RecState.countdown = count
                    RecState.post()
                    notifyRec()
                }
            }

            // Wait for the permission window to leave the compositor before starting the engine.
            val remaining = (notBefore - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (wake.await(remaining, TimeUnit.MILLISECONDS)) throw CancellationException()

            val cands = if (srcScreen) Caps.candidates(this, prefs) else emptyList()
            if (wake.count == 0L) throw CancellationException()
            if (srcScreen && cands.isEmpty()) throw Caps.NoHardwareEncoder()
            val out = Outputs.create(this, prefs, srcScreen, session.perf).also { prepared = it }
            if (wake.count == 0L) throw CancellationException()
            val cfg = Engine.Cfg(
                srcScreen, srcSys, srcMic, cands,
                resources.displayMetrics.densityDpi,
                prefs.sampleRate, prefs.audioKbps * 1000, prefs.sysGain, prefs.micGain
            )
            val eng = Engine(cfg, capture, out, onAudioOmitted = {
                main.post {
                    if (activeStart === session && !destroyed && wake.count != 0L &&
                        RecState.s != RecState.S.SAVING) Ui.toast(this, R.string.gate_audio_omitted)
                }
            }, onFirstPrimarySample = {
                session.perf?.mark(RecordingPerf.Phase.FIRST_SAMPLE)
                main.post {
                    if (activeStart !== session || RecState.s != RecState.S.COUNTDOWN) return@post
                    session.firstPrimarySample = true
                    completeStart(session)
                }
            }, perf = session.perf) { msg ->
                main.post {
                    if (activeStart !== session) return@post
                    Log.w("LiteRec", msg)
                    if (engine != null) stopRecording(updateNotification = !destroyed)
                }
            }
            eng.start { wake.count != 0L }
            main.post {
                if (activeStart !== session) {
                    Thread({
                        runCatching { eng.stop() }
                        runCatching { out.finish(false) }
                    }, "rec-finish").start()
                    return@post
                }
                engine = eng
                output = out
                completeStart(session)
            }
        } catch (e: Throwable) {
            runCatching { prepared?.finish(false) }
            main.post {
                if (activeStart !== session) return@post
                if (wake.count != 0L && e !is CancellationException) {
                    Log.w("QingLu", "Could not start recording", e)
                    Ui.toast(this, when {
                        e is Caps.NoHardwareEncoder -> R.string.rec_hardware_encoder_unavailable
                        e is SecurityException && capture != null -> R.string.rec_projection_failed
                        else -> R.string.rec_start_failed
                    })
                }
                reportPerf(session.perf)
                cleanup()
            }
        }
    }

    private fun completeStart(session: CaptureStart) {
        if (activeStart !== session || RecState.s != RecState.S.COUNTDOWN) return
        val eng = engine ?: return
        val out = checkNotNull(output)
        if (destroyed || session.wake.count == 0L || eng.failureMessage != null) {
            stopRecording(updateNotification = !destroyed)
            return
        }
        if (!session.claimRecording()) return

        val chosen = eng.chosen
        RecState.beginTimer(eng.playbackElapsedMs())
        RecState.videoProfile = chosen?.let { RecState.VideoProfile(it, eng.chosenBitrate) }
        RecState.s = RecState.S.RECORDING
        session.perf?.mark(RecordingPerf.Phase.RECORDING)
        if (out.fellBack) Ui.toast(this, R.string.rec_folder_fallback)
        if (chosen != null && !chosen.requested) {
            Ui.toast(this, getString(R.string.compat_video_adapted, chosen.label))
        }
        RecordingFeedback.started(this)
        RecState.post()
        notifyRec()
        main.postDelayed(storageCheck, 5000L)
    }

    @Suppress("DEPRECATION")
    private fun registerSafetyReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                stopRecording(updateNotification = !destroyed)
            }
        }
        val events = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_SHUTDOWN)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, events, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(receiver, events)
            safetyReceiver = receiver
        } catch (e: RuntimeException) {
            Log.w("LiteRec", "Unable to register recording safety events", e)
        }
    }

    private fun unregisterSafetyReceiver() {
        val receiver = safetyReceiver ?: return
        safetyReceiver = null
        try { unregisterReceiver(receiver) } catch (_: IllegalArgumentException) { }
    }

    private fun markHighlight() {
        if (RecState.s != RecState.S.RECORDING || !srcScreen) return
        val eng = engine ?: return
        highlightTimes.add(eng.elapsedUs())
        RecState.highlightCount = highlightTimes.size
        RecState.post()
    }

    // ------------------------------------------------------------ pause / stop

    private fun pause(p: Boolean) {
        val e = engine ?: return
        if (p && RecState.s == RecState.S.RECORDING) {
            e.pause()
            RecState.pauseTimer()
            RecState.s = RecState.S.PAUSED
        } else if (!p && RecState.s == RecState.S.PAUSED) {
            e.resume()
            RecState.resumeTimer()
            RecState.s = RecState.S.RECORDING
        } else return
        RecState.post()
        notifyRec()
    }

    private fun stopRecording(updateNotification: Boolean = true) {
        val perf = activeStart?.perf
        when (RecState.s) {
            RecState.S.COUNTDOWN -> {
                perf?.mark(RecordingPerf.Phase.STOP_REQUESTED)
                activeStart?.wake?.countDown()
                val pending = engine ?: return
                RecState.beginTimer(pending.playbackElapsedMs())
            }
            RecState.S.RECORDING, RecState.S.PAUSED -> perf?.mark(RecordingPerf.Phase.STOP_REQUESTED)
            else -> return
        }
        if (RecState.s == RecState.S.RECORDING) RecState.pauseTimer()
        RecState.s = RecState.S.SAVING
        perf?.mark(RecordingPerf.Phase.SAVING)
        RecState.post()
        if (updateNotification) notifyRec()
        main.removeCallbacks(storageCheck)
        unregisterSafetyReceiver()
        val marks = highlightTimes.toList()
        highlightTimes.clear()
        highlightTimes.trimToSize()
        val durationMs = RecState.elapsed()
        val cancelled = activeStart?.wake?.count == 0L
        val eng = engine
        val out = output
        engine = null
        output = null
        val capture = projection
        val callback = projectionCallback
        projection = null
        projectionCallback = null
        Thread({ finalizeRecording(eng, out, marks, durationMs, cancelled, capture, callback, perf) }, "rec-finish").start()
    }

    private fun finalizeRecording(
        eng: Engine?, out: Output?, marks: List<Long>, durationMs: Long, cancelled: Boolean,
        capture: MediaProjection?, callback: MediaProjection.Callback?, perf: RecordingPerf?
    ) {
        val muxed = try {
            eng?.stop() ?: false
        } catch (e: Throwable) {
            Log.w("LiteRec", "Could not finalize the muxer", e)
            false
        } finally {
            releaseProjection(capture, callback)
        }
        val playable = muxed && out != null && runCatching { out.isPlayable() }.getOrDefault(false)
        if (playable) perf?.mark(RecordingPerf.Phase.VERIFIED)
        val bytes = if (playable) runCatching { out?.sizeBytes() ?: -1L }.getOrDefault(-1L)
            else -1L
        val ok = try {
            out?.finish(playable)
            if (playable) perf?.mark(RecordingPerf.Phase.PUBLISHED)
            playable
        } catch (e: Exception) {
            Log.w("LiteRec", "Could not publish the recording", e)
            false
        }
        val sidecarFailed = if (ok && out?.video == true && eng != null && marks.isNotEmpty()) {
            val origin = eng.fileOriginUs()
            val text = buildString {
                marks.forEachIndexed { index, pts ->
                    appendLine(getString(R.string.monitor_mark_line, Highlights.timecode(pts - origin), index + 1))
                }
            }
            try {
                out.writeHighlights(text)
                false
            } catch (e: Exception) {
                Log.w("LiteRec", "Could not write highlight file", e)
                true
            }
        } else false
        perf?.mark(RecordingPerf.Phase.SIDECAR)
        val failed = eng?.failureMessage != null
        main.post {
            if (ok && out != null) {
                RecState.lastUri = out.uri
                RecState.lastName = out.name
                RecState.lastVideo = out.video
                val time = Ui.fmtTime(durationMs)
                val feedback = if (bytes > 0L) getString(R.string.dot_saved_size, time, Ui.fmtSize(this, bytes))
                    else getString(R.string.dot_saved_feedback, time)
                val result = when {
                    failed -> getString(R.string.gate_saved_partial, feedback)
                    out.fellBack -> getString(R.string.gate_saved_default, feedback)
                    else -> feedback
                }
                val message = if (sidecarFailed) getString(R.string.dot_saved_marks_failed, result) else result
                RecordingFeedback.saved(this)
                Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
            } else if (!cancelled || failed) {
                Toast.makeText(applicationContext, getText(R.string.dot_recording_failed), Toast.LENGTH_SHORT).show()
            }
            reportPerf(perf)
            cleanup()
        }
    }

    private fun reportPerf(perf: RecordingPerf?) {
        if (BuildConfig.DEBUG && perf != null) {
            perf.mark(RecordingPerf.Phase.COMPLETED)
            Log.d("QingLuPerf", perf.report())
        }
    }

    private fun abort(msg: String) {
        Ui.toast(this, msg)
        cleanup()
    }

    private fun cleanup() {
        main.removeCallbacks(storageCheck)
        unregisterSafetyReceiver()
        activeStart = null
        engine = null
        output = null
        val finishedProjection = projection
        val callback = projectionCallback
        projection = null
        projectionCallback = null
        releaseProjection(finishedProjection, callback)
        RecState.videoProfile = null
        RecState.s = RecState.S.IDLE
        RecState.post()
        if (!destroyed) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(lastStartId)
        }
    }

    private fun releaseProjection(capture: MediaProjection?, callback: MediaProjection.Callback?) {
        if (capture == null) return
        if (callback != null) runCatching { capture.unregisterCallback(callback) }
        runCatching { capture.stop() }
    }

    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>) {
        if (args.size == 1 && args[0] == "--qinglu-perf") {
            writer.println("qinglu_process_cpu_ms=${android.os.Process.getElapsedCpuTime()}")
            writer.println("qinglu_elapsed_ns=${SystemClock.elapsedRealtimeNanos()}")
            Debug.getRuntimeStat("art.gc.bytes-allocated")?.let { writer.println("qinglu_art_bytes_allocated=$it") }
            if (BuildConfig.DEBUG) activeStart?.perf?.let { writer.println("qinglu_session_perf=${it.report()}") }
        } else {
            super.dump(fd, writer, args)
        }
    }

    override fun onDestroy() {
        destroyed = true
        stopRecording(updateNotification = false)
        main.removeCallbacks(storageCheck)
        unregisterSafetyReceiver()
        super.onDestroy()
    }

    // ------------------------------------------------------------ notifications

    private fun svc(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, RecorderService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    @Suppress("DEPRECATION")
    private fun recNotification(): Notification {
        val s = RecState.s
        val what = listOfNotNull(
            if (srcScreen) getText(R.string.rec_source_screen) else null,
            if (srcSys) getText(R.string.rec_source_device) else null,
            if (srcMic) getText(R.string.rec_source_mic) else null
        ).joinToString(" + ")
        val title = when (s) {
            RecState.S.COUNTDOWN -> if (RecState.countdown > 0)
                getString(R.string.monitor_countdown, RecState.countdown) else getText(R.string.monitor_wait)
            RecState.S.PAUSED -> getText(R.string.monitor_paused)
            RecState.S.SAVING -> getText(R.string.monitor_saving)
            else -> getText(R.string.rec_status_recording)
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Platform.notification(this, CH_REC)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(what)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        if (s == RecState.S.RECORDING) {
            b.setShowWhen(true).setUsesChronometer(true).setWhen(System.currentTimeMillis() - RecState.elapsed())
        } else {
            b.setShowWhen(false)
        }
        if (s == RecState.S.RECORDING) b.addAction(Notification.Action.Builder(0, getText(R.string.action_pause), svc(ACTION_PAUSE, 1)).build())
        if (s == RecState.S.RECORDING && srcScreen) {
            b.addAction(Notification.Action.Builder(0, getString(R.string.monitor_mark), svc(ACTION_MARK, 4)).build())
        }
        if (s == RecState.S.PAUSED) b.addAction(Notification.Action.Builder(0, getText(R.string.action_resume), svc(ACTION_RESUME, 2)).build())
        if (s != RecState.S.SAVING) b.addAction(Notification.Action.Builder(0, getText(R.string.monitor_stop), svc(ACTION_STOP, 3)).build())
        return b.build()
    }

    private fun notifyRec() {
        try {
            getSystemService(NotificationManager::class.java).notify(ID_REC, recNotification())
        } catch (e: RuntimeException) {
            Log.w("QingLu", "Could not update the recording notification", e)
        }
    }

}
