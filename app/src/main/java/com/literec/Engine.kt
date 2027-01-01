package com.literec

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One capture session, with independent codec callback threads and a single MP4 writer. */
class Engine internal constructor(
    private val cfg: Cfg,
    private val projection: MediaProjection?,
    private val out: Output,
    private val onAudioOmitted: () -> Unit,
    private val onFirstPrimarySample: () -> Unit,
    private val perf: RecordingPerf?,
    private val initCoordinator: CaptureInitCoordinator? = null,
    private val onVideoProfileFallback: (Caps.Cand, Int) -> Unit = { _, _ -> },
    private val onError: (String) -> Unit
) {
    class Cfg(
        val screen: Boolean, val sys: Boolean, val mic: Boolean,
        val cands: List<Caps.Cand>, val dpi: Int,
        val rate: Int, val audioBps: Int, val sysGain: Int, val micGain: Int,
        val splitMode: Int = SegmentSplitPolicy.MODE_OFF,
        val nextSegmentMuxer: (() -> android.media.MediaMuxer)? = null,
        val onStorageCheckNeeded: () -> Unit = {}
    )

    private val timeline = RecordingTimeline()
    private val displayLock = Any()
    @Volatile private var closing = false
    private val stopped = AtomicBoolean(false)
    private val errored = AtomicBoolean(false)
    private var lastSyncRequestNs = 0L
    private val syncFrame = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
    @Volatile private var workerError: String? = null
    val failureMessage: String?
        get() = workerError ?: if (::muxer.isInitialized && muxer.failed) muxer.error else null

    private lateinit var muxer: SafeMuxer
    var chosen: Caps.Cand? = null; private set
    var chosenBitrate = 0; private set

    @Volatile private var videoCodec: MediaCodec? = null
    @Volatile private var audioCodec: MediaCodec? = null
    private var videoThread: HandlerThread? = null
    private var audioThread: HandlerThread? = null
    private var videoHandler: Handler? = null
    private var audioHandler: Handler? = null
    private var surface: Surface? = null
    private var display: VirtualDisplay? = null
    @Volatile private var capture: RecordingAudio? = null
    private var audioInputStarted = false
    private val videoDone = CountDownLatch(1)
    private val audioDone = CountDownLatch(1)
    @Volatile private var videoKeyframesObserved = 0L
    private var watchdogFallbackTriggered = false
    private var watchdogActiveElapsedMs = 0L
    private var watchdogLastCheckNs = 0L
    private val zeroFrameWatchdog = object : Runnable {
        override fun run() {
            val nowNs = System.nanoTime()
            if (!timeline.isPaused && watchdogLastCheckNs > 0L) {
                watchdogActiveElapsedMs += ((nowNs - watchdogLastCheckNs) / 1_000_000L).coerceAtLeast(0L)
            }
            watchdogLastCheckNs = nowNs
            val action = ZeroFrameWatchdogPolicy.evaluate(
                activeElapsedMs = watchdogActiveElapsedMs,
                videoKeyframesProduced = videoKeyframesObserved,
                isPaused = timeline.isPaused,
                isClosing = closing,
                fallbackAlreadyTriggered = watchdogFallbackTriggered
            )
            when (action) {
                ZeroFrameWatchdogPolicy.Action.NONE -> {
                    if (!closing && videoKeyframesObserved == 0L && !watchdogFallbackTriggered) {
                        videoHandler?.postDelayed(this, ZeroFrameWatchdogPolicy.SYNC_POKE_MS)
                    }
                }
                ZeroFrameWatchdogPolicy.Action.REQUEST_SYNC_FRAME -> {
                    videoCodec?.let { requestSyncFrame(it, force = true) }
                    if (!closing && videoKeyframesObserved == 0L) {
                        videoHandler?.postDelayed(this, ZeroFrameWatchdogPolicy.SYNC_POKE_MS)
                    }
                }
                ZeroFrameWatchdogPolicy.Action.FALLBACK_TO_BASELINE_AVC -> {
                    triggerWatchdogBaselineAvcFallback()
                }
            }
        }
    }

    private fun fail(message: String) {
        if (errored.compareAndSet(false, true)) {
            workerError = message
            onError(message)
        }
    }

    val finalSegmentSaved: Boolean
        get() = ::muxer.isInitialized && muxer.finalSegmentSaved

    fun start(shouldStart: () -> Boolean = { true }) {
        val hasAudio = cfg.sys || cfg.mic
        muxer = SafeMuxer(
            newMuxer = out::newMuxer,
            videoRequired = cfg.screen,
            audioRequested = hasAudio,
            onAudioOmitted = {
                capture?.disable()
                onAudioOmitted()
            },
            onFirstPrimarySample = onFirstPrimarySample,
            perf = perf,
            splitMode = cfg.splitMode,
            nextSegmentMuxer = cfg.nextSegmentMuxer,
            onRequestVideoSync = {
                videoHandler?.post { videoCodec?.let { requestSyncFrame(it, force = true) } }
            },
            onBytesWrittenCheck = { cfg.onStorageCheckNeeded() }
        ) {
            fail("Couldn't write to the file ($it)")
        }
        try {
            requireActive(shouldStart)
            if (cfg.screen) {
                val thread = HandlerThread("QingLuVideoCodec").also { it.start() }
                videoThread = thread
                val handler = Handler(thread.looper)
                videoHandler = handler
                // Run selection on the callback looper, so format events see the chosen codec.
                val selection = FutureTask<Unit> { prepareVideo(shouldStart) }
                check(handler.post(selection))
                try { awaitCleanup { selection.get() } }
                catch (e: ExecutionException) { throw e.cause ?: e }
            }
            requireActive(shouldStart)
            if (hasAudio) {
                try { prepareAudio() } catch (e: Exception) { omitAudio(e) }
            }
            requireActive(shouldStart)
            timeline.start(nowUs())
            muxer.startClock(chosenBitrate)
            if (cfg.screen) {
                requireActive(shouldStart)
                val profile = checkNotNull(chosen)
                val inputSurface = checkNotNull(surface) { "Encoder input surface must be non-null" }
                initCoordinator?.onEncoderSurfaceCreated(hasNonNullSurface = true)
                val vdFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
                val codecVideoCaps = runCatching {
                    profile.codec.getCapabilitiesForType(profile.mime).videoCapabilities
                }.getOrNull()
                initCoordinator?.validateAndRecordVirtualDisplayCreation(
                    hasProjection = projection != null,
                    hasNonNullSurface = true,
                    flags = vdFlags,
                    width = profile.w,
                    height = profile.h,
                    widthAlignment = codecVideoCaps?.widthAlignment ?: 2,
                    heightAlignment = codecVideoCaps?.heightAlignment ?: 2
                )
                val createdDisplay = checkNotNull(checkNotNull(projection).createVirtualDisplay(
                    "QingLu", profile.w, profile.h, cfg.dpi,
                    vdFlags, inputSurface, null, null
                )) { "Screen capture returned no display" }
                synchronized(displayLock) {
                    display = createdDisplay
                    if (timeline.isPaused) {
                        try { createdDisplay.surface = null } catch (_: RuntimeException) { }
                    }
                }
                videoHandler?.post {
                    videoCodec?.let { requestSyncFrame(it, force = true) }
                    watchdogActiveElapsedMs = 0L
                    watchdogLastCheckNs = System.nanoTime()
                    videoHandler?.removeCallbacks(zeroFrameWatchdog)
                    videoHandler?.postDelayed(zeroFrameWatchdog, ZeroFrameWatchdogPolicy.SYNC_POKE_MS)
                }
            }
            requireActive(shouldStart)
            val input = capture
            if (input != null) {
                try {
                    input.start(checkNotNull(audioCodec))
                    audioInputStarted = true
                } catch (e: Exception) { omitAudio(e) }
            }
        } catch (e: Throwable) {
            closeSession()
            throw e
        }
    }

    private fun requireActive(shouldStart: () -> Boolean) {
        if (!shouldStart()) throw CancellationException()
    }

    fun pause() {
        if (!timeline.pause(nowUs())) return
        if (::muxer.isInitialized) muxer.onVideoPauseOrResume()
        synchronized(displayLock) {
            if (!closing) {
                try { display?.surface = null } catch (_: RuntimeException) { }
            }
        }
    }

    fun resume() {
        if (!timeline.resume(nowUs())) return
        if (::muxer.isInitialized) muxer.onVideoPauseOrResume()
        synchronized(displayLock) {
            if (!closing) {
                try { display?.surface = surface } catch (_: RuntimeException) { }
            }
        }
        videoHandler?.post {
            watchdogLastCheckNs = System.nanoTime()
            videoCodec?.let { requestSyncFrame(it, force = true) }
        }
    }

    fun stop(): Boolean = stopped.compareAndSet(false, true) && closeSession()

    private fun closeSession(): Boolean {
        closing = true
        videoHandler?.removeCallbacks(zeroFrameWatchdog)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        val activeDisplay = synchronized(displayLock) {
            val current = display
            display = null
            current
        }
        val hadDisplay = activeDisplay != null
        try { activeDisplay?.release() } catch (_: RuntimeException) { }
        capture?.endInput()
        if (hadDisplay) {
            videoHandler?.post {
                try { videoCodec?.signalEndOfInputStream() }
                catch (_: RuntimeException) { videoDone.countDown() }
            }
        }
        if (hadDisplay) awaitDrain(videoDone, deadline, "video")
        if (audioInputStarted && muxer.acceptsAudio) awaitDrain(audioDone, deadline, "audio")
        capture?.close()
        capture = null
        releaseAudioCodec()
        val codec = videoCodec
        videoCodec = null
        stopCodecThread(codec, videoHandler, videoThread)
        videoHandler = null
        videoThread = null
        try { surface?.release() } catch (_: RuntimeException) { }
        surface = null
        perf?.mark(RecordingPerf.Phase.PRODUCERS_CLOSED)
        return muxer.finish()
    }

    private fun awaitDrain(done: CountDownLatch, deadline: Long, track: String) {
        val drained = awaitCleanup {
            done.await((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        }
        if (!drained) fail("Timed out draining $track encoder")
    }

    private fun releaseAudioCodec() {
        val codec = audioCodec
        audioCodec = null
        stopCodecThread(codec, audioHandler, audioThread)
        audioThread = null
        audioHandler = null
    }

    private fun stopCodecThread(codec: MediaCodec?, handler: Handler?, thread: HandlerThread?) {
        if (codec != null) {
            checkNotNull(handler).post {
                try { codec.stop() } catch (_: RuntimeException) { }
                try { codec.release() } catch (_: RuntimeException) { }
            }
        }
        thread?.quitSafely()
        if (thread != null) awaitCleanup { thread.join() }
    }

    private fun nowUs() = System.nanoTime() / 1_000L

    fun elapsedUs(): Long = timeline.elapsedActiveUs(nowUs())

    fun fileOriginUs(): Long = muxer.firstPtsUs

    fun playbackElapsedMs(): Long = (elapsedUs() - fileOriginUs()).coerceAtLeast(0L) / 1_000L

    private fun videoFormat(c: Caps.Cand, tuned: Boolean): MediaFormat =
        MediaFormat.createVideoFormat(c.mime, c.w, c.h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, c.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, c.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (tuned) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (Build.VERSION.SDK_INT >= 29) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, c.fps.toFloat())
                setFloat(MediaFormat.KEY_OPERATING_RATE, c.fps.toFloat())
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                val caps = c.codec.getCapabilitiesForType(c.mime).encoderCapabilities
                if (caps?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                }
            }
        }

    private fun prepareVideo(shouldStart: () -> Boolean) {
        val callback = OutputCallback(video = true, videoDone)
        for (profile in cfg.cands) {
            requireActive(shouldStart)
            if (tryVideo(profile, callback, tuned = true)) return
            requireActive(shouldStart)
            if (tryVideo(profile, callback, tuned = false)) return
        }
        throw Caps.NoHardwareEncoder()
    }

    private fun tryVideo(profile: Caps.Cand, callback: OutputCallback, tuned: Boolean): Boolean {
        var codec: MediaCodec? = null
        var input: Surface? = null
        try {
            codec = MediaCodec.createByCodecName(profile.codec.name)
            codec.setCallback(callback, videoHandler)
            codec.configure(videoFormat(profile, tuned), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            input = codec.createInputSurface()
            codec.start()
        } catch (e: Exception) {
            // configure/start report legacy driver failures through both IllegalArgumentException
            // and MediaCodec.CodecException. Release this instance before retrying basic settings.
            Log.w("QingLu", "Hardware encoder rejected " + profile.label + ", tuned=$tuned", e)
            try { input?.release() } catch (_: RuntimeException) { }
            try { codec?.release() } catch (_: RuntimeException) { }
            return false
        }
        videoCodec = codec
        surface = input
        chosen = profile
        chosenBitrate = profile.bitrate
        return true
    }

    private fun prepareAudio() {
        val input = RecordingAudio(
            cfg,
            projection,
            { endUs, frames, rate -> timeline.mapAudioPts(endUs, frames, rate) },
            onError = ::audioFailed
        )
        capture = input
        input.prepare()
        val thread = HandlerThread("QingLuAudioCodec").also { it.start() }
        audioThread = thread
        val handler = Handler(thread.looper)
        audioHandler = handler
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, cfg.rate, input.channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, cfg.audioBps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, RecordingAudio.CHUNK * input.channels * 2)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        audioCodec = codec
        codec.setCallback(OutputCallback(video = false, audioDone, input), handler)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    private fun omitAudio(error: Exception) {
        capture?.close()
        capture = null
        releaseAudioCodec()
        if (!muxer.abandonAudio()) throw error
        Log.w("QingLu", "Audio initialization failed, keeping video", error)
    }

    private fun audioFailed(message: String) {
        audioDone.countDown()
        if (!closing && !muxer.abandonAudio()) fail("Audio recording stopped: $message")
    }

    /**
     * Triggered on `videoHandler` when 2.0s pass with 0 video keyframes and no exception.
     * Seamlessly hot-swaps to baseline H.264 + 1080p + 60 FPS + 15 Mbps without recreating VirtualDisplay.
     */
    private fun triggerWatchdogBaselineAvcFallback() {
        if (closing || watchdogFallbackTriggered || videoKeyframesObserved > 0L) return
        watchdogFallbackTriggered = true
        val fallbacks = Caps.watchdogFallbackCandidates(cfg.cands)
        if (fallbacks.isEmpty()) return
        if (!::muxer.isInitialized || !muxer.resetPreStartForEncoderFallback()) return

        val previousProfile = chosen
        Log.w("QingLu", "Zero video keyframes after 2.0s on ${previousProfile?.label}; falling back to baseline H.264")
        synchronized(displayLock) {
            if (!closing) {
                try { display?.surface = null } catch (_: RuntimeException) { }
            }
        }
        val staleCodec = videoCodec
        val staleSurface = surface
        videoCodec = null
        surface = null
        try { staleCodec?.stop() } catch (_: RuntimeException) { }
        try { staleCodec?.release() } catch (_: RuntimeException) { }
        try { staleSurface?.release() } catch (_: RuntimeException) { }

        val callback = OutputCallback(video = true, videoDone)
        var switched = false
        for (candidate in fallbacks) {
            if (closing) return
            if (tryVideo(candidate, callback, tuned = false) || tryVideo(candidate, callback, tuned = true)) {
                switched = true
                break
            }
        }
        if (!switched) {
            videoDone.countDown()
            fail("Zero-frame watchdog fallback could not start baseline H.264 encoder")
            return
        }

        val fallbackProfile = checkNotNull(chosen)
        val fallbackSurface = checkNotNull(surface)
        timeline.start(nowUs())
        synchronized(displayLock) {
            val vd = display
            if (!closing && vd != null) {
                if (previousProfile == null || fallbackProfile.w != previousProfile.w || fallbackProfile.h != previousProfile.h) {
                    try { vd.resize(fallbackProfile.w, fallbackProfile.h, cfg.dpi) } catch (_: RuntimeException) { }
                }
                if (!timeline.isPaused) {
                    try { vd.surface = fallbackSurface } catch (_: RuntimeException) { }
                }
            }
        }
        lastSyncRequestNs = 0L
        videoCodec?.let { requestSyncFrame(it, force = true) }
        onVideoProfileFallback(fallbackProfile, chosenBitrate)
    }

    // Call only on the video callback handler, after returning any outstanding output slot.
    private fun requestSyncFrame(codec: MediaCodec, force: Boolean = false) {
        if (closing || timeline.isPaused) return
        val now = System.nanoTime()
        if (!force && now - lastSyncRequestNs < 500_000_000L) return
        lastSyncRequestNs = now
        try { codec.setParameters(syncFrame) } catch (_: RuntimeException) { }
    }

    private inner class OutputCallback(
        private val video: Boolean,
        private val done: CountDownLatch,
        private val input: RecordingAudio? = null
    ) : MediaCodec.Callback() {
        private val stats = if (video) perf?.video else perf?.audio
        private fun active(codec: MediaCodec) = codec === (if (video) videoCodec else audioCodec)

        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            if (active(codec)) input?.offer(index)
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (active(codec)) muxer.addTrack(video, format)
        }

        private fun timestamp(info: MediaCodec.BufferInfo): Long {
            if (!video) return timeline.filterEncodedAudioOutputPts(info.presentationTimeUs)
            val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
            val pts = timeline.mapVideoPts(info.presentationTimeUs, nowUs(), isKeyFrame)
            if (pts >= 0L) {
                stats?.observeVideoPts(pts, 0L, checkNotNull(chosen).fps)
            }
            return pts
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (!active(codec)) return
            val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            try {
                var requestKey = false
                try {
                    val isCodecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (info.size > 0 && isCodecConfig) {
                        val rawBuf = codec.getOutputBuffer(index)
                        if (rawBuf != null) {
                            val csdCopy = ByteArray(info.size)
                            val slice = rawBuf.duplicate()
                            slice.limit(info.offset + info.size)
                            slice.position(info.offset)
                            slice.get(csdCopy)
                            val latestFmt = runCatching { codec.outputFormat }.getOrNull()
                            muxer.onCodecConfig(video, latestFmt, csdCopy)
                        }
                    } else if (info.size > 0) {
                        if (stats != null) stats.codecSamples++
                        val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        val pts = timestamp(info)
                        if (pts >= 0) {
                            if (video && isKeyFrame) videoKeyframesObserved++
                            val bytes = checkNotNull(codec.getOutputBuffer(index))
                            requestKey = muxer.write(video, bytes, info, pts)
                        } else {
                            if (stats != null) stats.timelineFiltered++
                            if (video && !timeline.isPaused) requestKey = true
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
                if (video && requestKey) requestSyncFrame(codec)
            } catch (e: RuntimeException) {
                codecFailed(e.message ?: e.javaClass.simpleName)
            } finally {
                if (eos) {
                    perf?.mark(if (video) RecordingPerf.Phase.VIDEO_EOS else RecordingPerf.Phase.AUDIO_EOS)
                    done.countDown()
                }
            }
        }

        override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) {
            if (active(codec)) codecFailed(error.diagnosticInfo)
        }

        private fun codecFailed(message: String) {
            done.countDown()
            if (video) {
                if (!closing) fail("Video encoder stopped: $message")
            } else {
                input?.disable()
                audioFailed(message)
            }
        }
    }
}

/** Finish a lifecycle wait before propagating the caller's interrupt status. */
internal inline fun <T> awaitCleanup(wait: () -> T): T {
    var interrupted = false
    try {
        while (true) {
            try { return wait() } catch (_: InterruptedException) { interrupted = true }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}
