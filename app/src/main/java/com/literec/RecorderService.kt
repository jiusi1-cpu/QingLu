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
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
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
        const val X_FROM_NOTIFICATION = "from_notification"
        private const val ID_REC = 1
        private const val POST_CONSENT_DELAY_MS = 400L
    }

    internal data class PartResult(val output: Output, val ok: Boolean, val bytes: Long)

    internal class SegmentSession(val baseName: String, first: Output) {
        @Volatile var currentOutput: Output = first
        var nextPartIndex = 2
        val completedParts = CopyOnWriteArrayList<PartResult>()
        val publishThreads = CopyOnWriteArrayList<Thread>()
        @Volatile var lowStorageStopped = false
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var dndController: DndSessionController
    private var notificationLocales: LocaleList? = null
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var engine: Engine? = null
    private var output: Output? = null
    private var segmentSession: SegmentSession? = null
    private var sessionOverlay: FloatingOverlayPanel? = null
    private var resumePending = false
    private val deferredResume = Runnable {
        resumePending = false
        if (!destroyed && RecState.s == RecState.S.PAUSED) pause(false)
    }
    private val overlaySyncListener = Runnable {
        syncSessionOverlay()
        sessionOverlay?.render()
    }
    private var lastStartId = 0
    private var destroyed = false
    private val highlightTimes = ArrayList<Long>()
    internal class CaptureStart(val perf: RecordingPerf?) {
        val wake = CountDownLatch(1)
        val coordinator = CaptureInitCoordinator()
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
            if (checkAndHandleLowStorage()) return
            main.postDelayed(this, StorageGuardPolicy.POLL_INTERVAL_MS)
        }
    }
    private val notificationTick = object : Runnable {
        override fun run() {
            if (destroyed || RecState.s != RecState.S.RECORDING) return
            notifyRec()
            val elapsed = activeElapsedMs()
            main.postDelayed(this, (1_000L - elapsed % 1_000L).coerceAtLeast(200L))
        }
    }

    private fun activeElapsedMs(): Long =
        (engine?.playbackElapsedMs() ?: RecState.elapsed()).coerceAtLeast(0L)

    private fun scheduleNotificationTick() {
        main.removeCallbacks(notificationTick)
        if (!destroyed && RecState.s == RecState.S.RECORDING) {
            val elapsed = activeElapsedMs()
            main.postDelayed(notificationTick, (1_000L - elapsed % 1_000L).coerceAtLeast(200L))
        }
    }

    private fun checkAndHandleLowStorage(): Boolean {
        if (RecState.s != RecState.S.RECORDING && RecState.s != RecState.S.PAUSED) return false
        return try {
            val currentOut = segmentSession?.currentOutput ?: output
            val free = currentOut?.stagingFreeBytes()
                ?: StatFs(Environment.getExternalStorageDirectory().path).availableBytes
            if (StorageGuardPolicy.isLowStorage(free)) {
                Log.w("QingLu", "Finalizing because free storage is below 500 MB ($free bytes)")
                segmentSession?.lowStorageStopped = true
                stopRecording()
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        dndController = DndSessionController(
            gateway = object : DndSessionController.Gateway {
                override fun isPolicyAccessGranted(): Boolean =
                    getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true
                override fun getCurrentInterruptionFilter(): Int =
                    getSystemService(NotificationManager::class.java)?.currentInterruptionFilter
                        ?: DndSessionController.FILTER_UNKNOWN
                override fun setInterruptionFilter(filter: Int) {
                    getSystemService(NotificationManager::class.java)?.setInterruptionFilter(filter)
                }
            },
            saveBackupFilter = { prefs.dndRestoreFilter = it },
            clearBackupFilter = { prefs.dndRestoreFilter = -1 }
        )
        RecState.listeners.add(overlaySyncListener)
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
        Platform.ensureRecordingControlChannel(this)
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
            ACTION_PAUSE -> { handlePauseCommand() }
            ACTION_RESUME -> {
                handleResumeCommand(intent.getBooleanExtra(X_FROM_NOTIFICATION, false))
            }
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
        if (ControlModePolicy.shouldBlockStartForMissingNotification(
                prefs.controlMode,
                Platform.isNotificationControlReady(this)
            )
        ) {
            abort(getString(R.string.compat_notify_required_hint))
            return
        }
        if (!(projecting || srcMic)) {
            cleanup()
            return
        }

        val types = AndroidCompatPolicy.recorderForegroundServiceTypes(
            sdkInt = Build.VERSION.SDK_INT,
            projecting = projecting,
            captureMic = srcMic
        )
        try {
            Platform.promote(this, ID_REC, recNotification(), types)
        } catch (e: Exception) {
            Log.w("QingLu", "Could not promote the recorder to foreground", e)
            abort(getString(R.string.rec_start_failed))
            return
        }
        val session = CaptureStart(if (BuildConfig.DEBUG) RecordingPerf() else null)
        session.perf?.mark(RecordingPerf.Phase.START_REQUESTED)
        session.coordinator.onForegroundPromoted()
        activeStart = session
        if (projecting && data != null) {
            try {
                val p = checkNotNull(getSystemService(MediaProjectionManager::class.java).getMediaProjection(result, data)) {
                    getString(R.string.glass_projection_denied)
                }
                projection = p
                session.coordinator.onProjectionAcquired()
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
                session.coordinator.onCallbackRegistered()
            } catch (e: Exception) {
                Log.w("QingLu", "MediaProjection acquisition failed", e)
                abort(getString(R.string.rec_projection_failed))
                return
            }
        }

        val now = SystemClock.elapsedRealtime()
        var hiddenNow = false
        if (srcScreen && !ControlModePolicy.shouldShowOverlayDuringRecording(prefs.controlMode)) {
            hiddenNow = FloatingOverlayService.hideWindowImmediately()
        }
        val lastHiddenAt = FloatingOverlayService.lastWindowHiddenElapsedMs
        val hadOverlayThisStart = hiddenNow || (lastHiddenAt > 0L && now - lastHiddenAt <= 5_000L)
        session.coordinator.onOverlayPrepare(
            controlMode = prefs.controlMode,
            screenCapture = srcScreen,
            hadVisibleOverlay = hadOverlayThisStart,
            nowMs = if (hadOverlayThisStart && lastHiddenAt > 0L) lastHiddenAt else now
        )
        highlightTimes.clear()
        RecState.highlightCount = 0
        RecState.videoProfile = null
        val n = if (i.getBooleanExtra(X_SKIP_COUNTDOWN, false)) 0 else prefs.countdown
        val notBefore = ControlModePolicy.computeCaptureStartDeadlineMs(
            projecting = srcScreen || srcSys,
            screenCapture = srcScreen,
            controlMode = prefs.controlMode,
            consentAtMs = i.getLongExtra(X_CONSENT_AT, now),
            nowMs = now,
            postConsentDelayMs = POST_CONSENT_DELAY_MS,
            lastOverlayHiddenAtMs = if (hadOverlayThisStart) lastHiddenAt else 0L,
            overlayClearDelayMs = ControlModePolicy.NOTIFICATION_OVERLAY_CLEAR_DELAY_MS
        )
        RecState.countdown = n
        RecState.s = RecState.S.COUNTDOWN
        RecState.captureAuthorizedPendingStart = false
        dndController.onRecordingStart(prefs.autoDnd)
        syncSessionOverlay()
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

            // Wait for the permission window and any hidden standby ball to leave SurfaceFlinger before starting the engine.
            val remaining = (notBefore - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (wake.await(remaining, TimeUnit.MILLISECONDS)) throw CancellationException()
            if (session.coordinator.overlayHidden) {
                val extraClearWait = (session.coordinator.overlayHiddenAtMs +
                    ControlModePolicy.NOTIFICATION_OVERLAY_CLEAR_DELAY_MS -
                    SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (extraClearWait > 0L && wake.await(extraClearWait, TimeUnit.MILLISECONDS)) {
                    throw CancellationException()
                }
            }
            session.coordinator.onOverlayClearWaitCompleted(SystemClock.elapsedRealtime())

            val cands = if (srcScreen) Caps.candidates(this, prefs) else emptyList()
            if (wake.count == 0L) throw CancellationException()
            if (srcScreen && cands.isEmpty()) throw Caps.NoHardwareEncoder()
            val baseName = Outputs.fileName(prefs, srcScreen)
            val out = Outputs.createForBase(this, prefs, srcScreen, baseName, session.perf).also { prepared = it }
            val segSession = SegmentSession(baseName, out)
            if (wake.count == 0L) throw CancellationException()
            val cfg = Engine.Cfg(
                srcScreen, srcSys, srcMic, cands,
                resources.displayMetrics.densityDpi,
                prefs.sampleRate, prefs.audioKbps * 1000, prefs.sysGain, prefs.micGain,
                splitMode = prefs.autoSplitMode,
                nextSegmentMuxer = { rotateSegmentOutput(segSession, session.perf) },
                onStorageCheckNeeded = {
                    main.post { if (activeStart === session) checkAndHandleLowStorage() }
                }
            )
            val eng = Engine(
                cfg = cfg,
                projection = capture,
                out = out,
                onAudioOmitted = {
                    main.post {
                        if (activeStart === session && !destroyed && wake.count != 0L &&
                            RecState.s != RecState.S.SAVING) Ui.toast(this, R.string.gate_audio_omitted)
                    }
                },
                onFirstPrimarySample = {
                    session.perf?.mark(RecordingPerf.Phase.FIRST_SAMPLE)
                    main.post {
                        if (activeStart !== session || RecState.s != RecState.S.COUNTDOWN) return@post
                        session.firstPrimarySample = true
                        completeStart(session)
                    }
                },
                perf = session.perf,
                initCoordinator = session.coordinator,
                onVideoProfileFallback = { fallbackCand, fallbackBps ->
                    main.post {
                        if (activeStart !== session || destroyed) return@post
                        RecState.videoProfile = RecState.VideoProfile(fallbackCand, fallbackBps)
                        RecState.post()
                        if (RecState.s == RecState.S.RECORDING) {
                            Ui.toast(this, getString(R.string.compat_video_adapted, fallbackCand.label))
                        }
                    }
                }
            ) { msg ->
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
                output = segSession.currentOutput
                segmentSession = segSession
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
        syncSessionOverlay()
        RecState.post()
        notifyRec()
        scheduleNotificationTick()
        main.postDelayed(storageCheck, StorageGuardPolicy.POLL_INTERVAL_MS)
    }

    private fun rotateSegmentOutput(segSession: SegmentSession, perf: RecordingPerf?): android.media.MediaMuxer {
        val finishedOut = segSession.currentOutput
        val nextBase = SegmentSplitPolicy.segmentBaseName(segSession.baseName, segSession.nextPartIndex++)
        val nextOut = Outputs.createForBase(this, prefs, srcScreen, nextBase, perf)
        segSession.currentOutput = nextOut
        main.post { if (segmentSession === segSession) output = nextOut }
        val publishJob = Thread({
            val playable = runCatching { finishedOut.isPlayable() }.getOrDefault(false)
            val size = if (playable) runCatching { finishedOut.sizeBytes() }.getOrDefault(-1L) else -1L
            val publishedOk = try {
                finishedOut.finish(playable)
                playable
            } catch (e: Exception) {
                Log.w("QingLu", "Could not publish split segment", e)
                false
            }
            segSession.completedParts.add(PartResult(finishedOut, publishedOk, size))
        }, "rec-part-publish")
        segSession.publishThreads.add(publishJob)
        publishJob.start()
        return nextOut.newMuxer()
    }

    private fun syncSessionOverlay() {
        if (!ControlModePolicy.shouldShowOverlayDuringRecording(prefs.controlMode) && RecState.s != RecState.S.IDLE) {
            FloatingOverlayService.hideWindowImmediately()
        }
        val wantOverlay = !destroyed &&
            RecState.s != RecState.S.IDLE &&
            ControlModePolicy.shouldShowSessionOverlay(
                controlMode = prefs.controlMode,
                persistentOverlayActive = FloatingOverlayService.isRunning,
                canDrawOverlays = Settings.canDrawOverlays(this)
            )
        if (wantOverlay) {
            if (sessionOverlay == null) {
                try {
                    val panel = FloatingOverlayPanel(
                        context = this,
                        prefs = prefs,
                        startRecording = {},
                        togglePauseRecording = {
                            if (RecState.s == RecState.S.PAUSED) handleResumeCommand(fromNotification = false)
                            else handlePauseCommand()
                        },
                        stopRecording = { stopRecording(); true },
                        hideOverlay = ::dismissSessionOverlay,
                        onWindowLost = ::dismissSessionOverlay
                    )
                    sessionOverlay = panel
                    panel.show()
                } catch (e: RuntimeException) {
                    Log.w("QingLu", "Could not open session overlay capsule", e)
                    sessionOverlay = null
                }
            }
        } else {
            dismissSessionOverlay()
        }
    }

    private fun dismissSessionOverlay() {
        val panel = sessionOverlay ?: return
        sessionOverlay = null
        panel.dismiss()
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
            if (Build.VERSION.SDK_INT >= 33 &&
                AndroidCompatPolicy.requiresExplicitReceiverExportFlags(Build.VERSION.SDK_INT)
            ) {
                registerReceiver(receiver, events, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, events)
            }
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

    private fun cancelPendingResume() {
        resumePending = false
        main.removeCallbacks(deferredResume)
    }

    private fun handlePauseCommand(): Boolean {
        cancelPendingResume()
        if (RecState.s != RecState.S.RECORDING) return false
        pause(true)
        return true
    }

    private fun handleResumeCommand(fromNotification: Boolean): Boolean {
        if (RecState.s != RecState.S.PAUSED) return false
        val delayMs = ControlModePolicy.resumeDelayMs(fromNotification)
        if (delayMs <= 0L) {
            cancelPendingResume()
            pause(false)
            return true
        }
        if (!resumePending) {
            resumePending = true
            main.postDelayed(deferredResume, delayMs)
        }
        return true
    }

    private fun pause(p: Boolean) {
        val e = engine ?: return
        if (p && RecState.s == RecState.S.RECORDING) {
            e.pause()
            dndController.onPause()
            RecState.pauseTimer()
            RecState.s = RecState.S.PAUSED
        } else if (!p && RecState.s == RecState.S.PAUSED) {
            e.resume()
            dndController.onResume()
            RecState.resumeTimer()
            RecState.s = RecState.S.RECORDING
        } else return
        RecState.post()
        notifyRec()
        scheduleNotificationTick()
    }

    private fun stopRecording(updateNotification: Boolean = true) {
        cancelPendingResume()
        dndController.restore()
        val perf = activeStart?.perf
        when (RecState.s) {
            RecState.S.COUNTDOWN -> {
                perf?.mark(RecordingPerf.Phase.STOP_REQUESTED)
                activeStart?.wake?.countDown()
                val pending = engine
                if (pending == null) {
                    cleanup()
                    return
                }
                RecState.beginTimer(pending.playbackElapsedMs())
            }
            RecState.S.RECORDING, RecState.S.PAUSED -> perf?.mark(RecordingPerf.Phase.STOP_REQUESTED)
            else -> return
        }
        if (RecState.s == RecState.S.RECORDING) RecState.pauseTimer()
        RecState.s = RecState.S.SAVING
        perf?.mark(RecordingPerf.Phase.SAVING)
        RecState.post()
        main.removeCallbacks(notificationTick)
        if (updateNotification) notifyRec()
        main.removeCallbacks(storageCheck)
        unregisterSafetyReceiver()
        val marks = highlightTimes.toList()
        highlightTimes.clear()
        highlightTimes.trimToSize()
        val durationMs = RecState.elapsed()
        val cancelled = activeStart?.wake?.count == 0L
        val eng = engine
        val segs = segmentSession
        val out = segs?.currentOutput ?: output
        engine = null
        output = null
        segmentSession = null
        val capture = projection
        val callback = projectionCallback
        projection = null
        projectionCallback = null
        Thread({ finalizeRecording(eng, out, segs, marks, durationMs, cancelled, capture, callback, perf) }, "rec-finish").start()
    }

    private fun finalizeRecording(
        eng: Engine?, out: Output?, segs: SegmentSession?, marks: List<Long>, durationMs: Long,
        cancelled: Boolean, capture: MediaProjection?, callback: MediaProjection.Callback?, perf: RecordingPerf?
    ) {
        try {
            val muxed = try {
                eng?.stop() ?: false
            } catch (e: Throwable) {
                Log.w("LiteRec", "Could not finalize the muxer", e)
                false
            } finally {
                releaseProjection(capture, callback)
            }
            segs?.publishThreads?.forEach { job -> awaitCleanup { job.join() } }

            val finalTailSaved = muxed && (eng == null || eng.finalSegmentSaved || segs == null || segs.completedParts.isEmpty())
            val finalPlayable = finalTailSaved && out != null && runCatching { out.isPlayable() }.getOrDefault(false)
            if (finalPlayable) perf?.mark(RecordingPerf.Phase.VERIFIED)
            val finalBytes = if (finalPlayable) runCatching { out?.sizeBytes() ?: -1L }.getOrDefault(-1L) else -1L
            val finalOk = try {
                out?.finish(finalPlayable)
                if (finalPlayable) perf?.mark(RecordingPerf.Phase.PUBLISHED)
                finalPlayable
            } catch (e: Exception) {
                Log.w("LiteRec", "Could not publish the recording", e)
                false
            }

            val allSavedParts = buildList {
                segs?.completedParts?.filter { it.ok }?.let(::addAll)
                if (finalOk && out != null) add(PartResult(out, true, finalBytes))
            }
            val primaryOut = allSavedParts.lastOrNull()?.output
            val ok = allSavedParts.isNotEmpty()
            val totalBytes = allSavedParts.sumOf { it.bytes.coerceAtLeast(0L) }
            val anyFellBack = allSavedParts.any { it.output.fellBack }

            val sidecarOut = allSavedParts.firstOrNull()?.output
            val sidecarFailed = if (ok && sidecarOut?.video == true && eng != null && marks.isNotEmpty()) {
                val origin = eng.fileOriginUs()
                val text = buildString {
                    marks.forEachIndexed { index, pts ->
                        appendLine(getString(R.string.monitor_mark_line, Highlights.timecode(pts - origin), index + 1))
                    }
                }
                try {
                    sidecarOut.writeHighlights(text)
                    false
                } catch (e: Exception) {
                    Log.w("LiteRec", "Could not write highlight file", e)
                    true
                }
            } else false
            perf?.mark(RecordingPerf.Phase.SIDECAR)
            val failed = eng?.failureMessage != null
            val lowStorage = segs?.lowStorageStopped == true
            main.post {
                if (ok && primaryOut != null) {
                    RecState.lastUri = primaryOut.uri
                    RecState.lastName = primaryOut.name
                    RecState.lastVideo = primaryOut.video
                    val time = Ui.fmtTime(durationMs)
                    val baseFeedback = if (totalBytes > 0L) getString(R.string.dot_saved_size, time, Ui.fmtSize(this, totalBytes))
                        else getString(R.string.dot_saved_feedback, time)
                    val segmentedFeedback = if (allSavedParts.size > 1) {
                        getString(R.string.dot_saved_segments, baseFeedback, allSavedParts.size)
                    } else {
                        baseFeedback
                    }
                    val result = when {
                        lowStorage -> getString(R.string.rec_low_storage_saved, segmentedFeedback)
                        failed -> getString(R.string.gate_saved_partial, segmentedFeedback)
                        anyFellBack -> getString(R.string.gate_saved_default, segmentedFeedback)
                        else -> segmentedFeedback
                    }
                    val message = if (sidecarFailed) getString(R.string.dot_saved_marks_failed, result) else result
                    RecordingFeedback.saved(this)
                    Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
                } else if (lowStorage) {
                    Toast.makeText(applicationContext, getText(R.string.rec_low_storage_stopped), Toast.LENGTH_LONG).show()
                } else if (!cancelled || failed) {
                    Toast.makeText(applicationContext, getText(R.string.dot_recording_failed), Toast.LENGTH_SHORT).show()
                }
                reportPerf(perf)
                cleanup()
            }
        } finally {
            dndController.restore()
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
        try {
            cancelPendingResume()
            main.removeCallbacks(notificationTick)
            main.removeCallbacks(storageCheck)
            unregisterSafetyReceiver()
            dismissSessionOverlay()
            activeStart = null
            engine = null
            output = null
            segmentSession = null
            val finishedProjection = projection
            val callback = projectionCallback
            projection = null
            projectionCallback = null
            releaseProjection(finishedProjection, callback)
            RecState.captureAuthorizedPendingStart = false
            RecState.videoProfile = null
            RecState.s = RecState.S.IDLE
            RecState.post()
            if (!destroyed) {
                FloatingOverlayService.restoreStandbyIfEligible(this)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(lastStartId)
            }
        } finally {
            dndController.restore()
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
        try {
            RecState.listeners.remove(overlaySyncListener)
            cancelPendingResume()
            main.removeCallbacks(notificationTick)
            dismissSessionOverlay()
            stopRecording(updateNotification = false)
            main.removeCallbacks(storageCheck)
            unregisterSafetyReceiver()
        } finally {
            if (::dndController.isInitialized) dndController.restore()
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------ notifications

    private fun svc(action: String, code: Int, fromNotification: Boolean = false): PendingIntent = PendingIntent.getService(
        this,
        code,
        Intent(this, RecorderService::class.java)
            .setAction(action)
            .apply { if (fromNotification) putExtra(X_FROM_NOTIFICATION, true) },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun recNotification(): Notification {
        val s = RecState.s
        val actions = ControlModePolicy.actionsForState(s)
        val what = listOfNotNull(
            if (srcScreen) getText(R.string.rec_source_screen) else null,
            if (srcSys) getText(R.string.rec_source_device) else null,
            if (srcMic) getText(R.string.rec_source_mic) else null
        ).joinToString(" + ")
        val elapsedMs = activeElapsedMs()
        val countdownText = if (RecState.countdown > 0) {
            getString(R.string.monitor_countdown, RecState.countdown)
        } else {
            getText(R.string.monitor_wait)
        }
        val title = ControlModePolicy.formatNotificationTitle(
            state = s,
            elapsedMs = elapsedMs,
            recordingLabel = getText(R.string.rec_status_recording),
            pausedLabel = getText(R.string.monitor_paused),
            savingLabel = getText(R.string.monitor_saving),
            waitLabel = getText(R.string.monitor_wait),
            countdownSeconds = RecState.countdown,
            countdownLabel = countdownText
        )
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Platform.recordingControlNotification(this)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(what)
            .setShowWhen(false)
            .setContentIntent(open)
        if (actions.showPause) {
            b.addAction(Notification.Action.Builder(0, getText(R.string.action_pause), svc(ACTION_PAUSE, 1)).build())
        }
        if (actions.showResume) {
            b.addAction(
                Notification.Action.Builder(
                    0,
                    getText(R.string.action_resume),
                    svc(ACTION_RESUME, 2, fromNotification = true)
                ).build()
            )
        }
        if (actions.showStop) {
            b.addAction(Notification.Action.Builder(0, getText(R.string.monitor_stop), svc(ACTION_STOP, 3)).build())
        }
        if (s == RecState.S.RECORDING && srcScreen) {
            b.addAction(Notification.Action.Builder(0, getString(R.string.monitor_mark), svc(ACTION_MARK, 4)).build())
        }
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
