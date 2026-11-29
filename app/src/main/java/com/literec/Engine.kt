package com.literec

import android.annotation.SuppressLint
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * One recording session. Each source is an independent pipeline and only exists if enabled:
 *   screen       -> VirtualDisplay -> MediaCodec(surface) ----------------\
 *   system audio -> AudioRecord(playback capture) -\                       >-> MediaMuxer -> file
 *   mic          -> AudioRecord(mic) --------------+-> mixer -> AAC -------/
 * All timestamps share one monotonic clock (System.nanoTime) and are forced to be increasing.
 */
class Engine(
    private val cfg: Cfg,
    private val projection: MediaProjection?,
    private val out: Output,
    private val onAudioOmitted: () -> Unit,
    private val onError: (String) -> Unit
) {
    class Cfg(
        val screen: Boolean, val sys: Boolean, val mic: Boolean,
        val cands: List<Caps.Cand>, val dpi: Int,
        val rate: Int, val audioBps: Int, val sysGain: Int, val micGain: Int
    )

    companion object {
        const val CHUNK = 1024 // frames per AAC input chunk
        private fun nowUs() = System.nanoTime() / 1000
    }

    @Volatile private var running = false
    @Volatile var paused = false; private set
    @Volatile private var needKey = false
    @Volatile private var stopDeadlineNs = Long.MAX_VALUE
    private var pauseStartUs = 0L
    @Volatile private var pausedTotalUs = 0L
    private var recordStartUs = 0L
    private val errored = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val requestSyncFrame = AtomicBoolean(false)
    @Volatile private var workerError: String? = null
    val failureMessage: String?
        get() = workerError ?: if (::muxer.isInitialized && muxer.failed) muxer.error else null

    private lateinit var muxer: SafeMuxer
    var chosen: Caps.Cand? = null; private set
    var chosenBitrate = 0; private set

    private var vEnc: MediaCodec? = null
    private var vSurface: Surface? = null
    private var vDisplay: VirtualDisplay? = null
    private var vThread: Thread? = null

    private var aEnc: MediaCodec? = null
    private var aThread: Thread? = null
    private var sysRec: AudioRecord? = null
    private var micRec: AudioRecord? = null
    private var outCh = 1

    private val hasAudio get() = cfg.sys || cfg.mic

    private fun fail(msg: String) {
        if (errored.compareAndSet(false, true)) {
            workerError = msg
            onError(msg)
        }
    }

    // ---------------------------------------------------------------- lifecycle

    fun start() {
        muxer = SafeMuxer(out.newMuxer(), cfg.screen, hasAudio, onAudioOmitted)
        try {
            if (cfg.screen) prepareVideo()
            if (hasAudio) {
                try { prepareAudio() }
                catch (e: Exception) {
                    releaseAudio()
                    if (!muxer.abandonAudio()) throw e
                    Log.w("LiteRec", "Audio initialization failed, keeping video", e)
                }
            }
            recordStartUs = nowUs()
            if (cfg.screen) {
                val c = checkNotNull(chosen)
                vDisplay = checkNotNull(checkNotNull(projection).createVirtualDisplay(
                    "LiteRec", c.w, c.h, cfg.dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, vSurface, null, null
                )) { "Screen capture returned no display" }
            }
            muxer.startClock()
            running = true
            if (aEnc != null) {
                aThread = Thread({ audioLoop() }, "rec-audio").also { it.start() }
            }
            if (cfg.screen) {
                vThread = Thread({ videoLoop() }, "rec-video").also { it.start() }
            }
        } catch (e: Throwable) {
            closeSession()
            throw e
        }
    }

    fun pause() {
        if (paused) return
        pauseStartUs = nowUs()
        paused = true
    }

    fun resume() {
        if (!paused) return
        pausedTotalUs += nowUs() - pauseStartUs
        needKey = true
        requestSyncFrame.set(true)
        paused = false
    }

    /** Finishes the file. Returns true if a playable file was written. */
    fun stop(): Boolean {
        if (!stopped.compareAndSet(false, true)) return false
        return closeSession()
    }

    private fun closeSession(): Boolean {
        stopDeadlineNs = System.nanoTime() + 4_000_000_000L
        try {
            try { vDisplay?.release() } catch (_: RuntimeException) { }
        } finally {
            vDisplay = null
            running = false
        }
        var interrupted = false
        for (thread in listOfNotNull(vThread, aThread)) {
            while (thread.isAlive) {
                try {
                    thread.join()
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        }
        try {
            releaseAudio()
            releaseCodec(vEnc)
            vEnc = null
            try { vSurface?.release() } catch (_: RuntimeException) { }
            vSurface = null
            return ::muxer.isInitialized && muxer.finish()
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun releaseCodec(codec: MediaCodec?) {
        if (codec == null) return
        try { codec.stop() } catch (_: RuntimeException) { }
        try { codec.release() } catch (_: RuntimeException) { }
    }

    private fun releaseAudio() {
        stopRecs()
        releaseCodec(aEnc)
        aEnc = null
    }

    private fun stopRecs() {
        for (r in listOf(sysRec, micRec)) {
            if (r == null) continue
            try { if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop() } catch (_: Exception) { }
            try { r.release() } catch (_: Exception) { }
        }
        sysRec = null; micRec = null
    }

    // ---------------------------------------------------------------- timestamps

    /** Raw monotonic timestamp -> file timestamp (µs from start, pauses removed). -1 = drop. */
    private fun adjust(rawUs: Long): Long {
        if (paused) return -1
        val t = rawUs - recordStartUs - pausedTotalUs
        return if (t < 0) 0 else t
    }

    /** Same monotonic clock and pause adjustment used to timestamp encoded samples. */
    fun elapsedUs(): Long {
        val end = if (paused) pauseStartUs else nowUs()
        return (end - recordStartUs - pausedTotalUs).coerceAtLeast(0L)
    }

    fun fileOriginUs(): Long = muxer.firstPtsUs

    fun playbackElapsedMs(): Long = (elapsedUs() - fileOriginUs()).coerceAtLeast(0L) / 1000L

    // ---------------------------------------------------------------- video

    private fun prepareVideo() {
        for (c in cfg.cands) {
            var codec: MediaCodec? = null
            var surface: Surface? = null
            try {
                val info = c.codec
                codec = MediaCodec.createByCodecName(info.name)
                val f = MediaFormat.createVideoFormat(c.mime, c.w, c.h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, c.bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, c.fps)
                    if (Build.VERSION.SDK_INT >= 29) {
                        setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, c.fps.toFloat())
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    try {
                        val enc = info.getCapabilitiesForType(c.mime).encoderCapabilities
                        if (enc?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true) {
                            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                        }
                    } catch (_: Exception) { }
                    // Keeps frames (and timestamps) flowing on a static screen so A/V stays in sync.
                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000L)
                }
                codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = codec.createInputSurface()
                codec.start()
                vEnc = codec; vSurface = surface; chosen = c
                chosenBitrate = c.bitrate
                return
            } catch (e: Exception) {
                Log.w("LiteRec", "Encoder ${c.codec.name} rejected ${c.label}", e)
                try { surface?.release() } catch (_: Exception) { }
                try { codec?.release() } catch (_: Exception) { }
            }
        }
        throw IllegalStateException("This device can't encode video with any available setting")
    }

    private fun videoLoop() {
        val enc = vEnc ?: return
        val info = MediaCodec.BufferInfo()
        var skew = Long.MIN_VALUE
        var eosSent = false
        try {
            while (true) {
                if (!running) {
                    if (System.nanoTime() >= stopDeadlineNs) break
                    if (!eosSent) {
                        eosSent = true
                        try { enc.signalEndOfInputStream() } catch (_: RuntimeException) { }
                    }
                } else if (requestSyncFrame.getAndSet(false)) {
                    try {
                        enc.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                    } catch (_: RuntimeException) { }
                }
                val i = enc.dequeueOutputBuffer(info, 10_000)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    muxer.addTrack(true, enc.outputFormat)
                } else if (i >= 0) {
                    val buf = enc.getOutputBuffer(i)
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val config = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (buf != null && info.size > 0 && !config) {
                        if (skew == Long.MIN_VALUE) {
                            // Normally video timestamps are CLOCK_MONOTONIC already; if not, learn the offset.
                            val d = info.presentationTimeUs - nowUs()
                            skew = if (abs(d) > 2_000_000L) d else 0L
                        }
                        var keep = true
                        if (needKey) {
                            if ((info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) needKey = false else keep = false
                        }
                        val pts = if (keep) adjust(info.presentationTimeUs - skew) else -1L
                        if (pts >= 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            info.presentationTimeUs = pts
                            muxer.write(true, buf, info)
                        }
                    }
                    enc.releaseOutputBuffer(i, false)
                    if (eos) break
                }
                muxer.poll()
                if (muxer.failed) { fail("Couldn't write to the file (${muxer.error})"); break }
            }
        } catch (e: Exception) {
            if (running) fail("Video encoder stopped: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- audio

    @SuppressLint("MissingPermission")
    private fun prepareAudio() {
        val rate = cfg.rate
        outCh = if (cfg.sys) 2 else 1
        if (Build.VERSION.SDK_INT >= 29 && cfg.sys) {
            val r = createPlaybackCapture(rate, checkNotNull(projection))
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); throw IllegalStateException("System audio capture unavailable") }
            sysRec = r
        }
        if (cfg.mic) {
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val minB = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(max(minB * 4, CHUNK * 2 * 8))
                .build()
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); throw IllegalStateException("Microphone unavailable") }
            micRec = r
        }
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, outCh).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, cfg.audioBps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK * 2 * 2 * 4)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        aEnc = enc
        enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
    }

    @android.annotation.TargetApi(29)
    @SuppressLint("MissingPermission")
    private fun createPlaybackCapture(rate: Int, projection: MediaProjection): AudioRecord {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val channel = AudioFormat.CHANNEL_IN_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val format = AudioFormat.Builder().setEncoding(encoding).setSampleRate(rate).setChannelMask(channel).build()
        val minBuffer = AudioRecord.getMinBufferSize(rate, channel, encoding)
        return AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(config)
            .setAudioFormat(format)
            .setBufferSizeInBytes(max(minBuffer * 4, CHUNK * 4 * 8))
            .build()
    }

    /** Small ring buffer of PCM samples; oldest samples are dropped on overflow. */
    private class Fifo(cap: Int) {
        private val b = ShortArray(cap)
        private var h = 0
        var size = 0; private set
        fun put(s: ShortArray, n: Int) {
            for (i in 0 until n) {
                if (size == b.size) { h = (h + 1) % b.size; size-- }
                b[(h + size) % b.size] = s[i]
                size++
            }
        }
        fun take(d: ShortArray, n: Int) {
            val m = min(n, size)
            for (i in 0 until m) { d[i] = b[h]; h = (h + 1) % b.size }
            size -= m
            for (i in m until n) d[i] = 0
        }
    }

    private fun clamp(v: Int): Short = (if (v > 32767) 32767 else if (v < -32768) -32768 else v).toShort()

    private fun audioLoop() {
        val enc = aEnc ?: return
        val rate = cfg.rate
        val chunk = CHUNK
        val chunkUs = chunk * 1_000_000L / rate
        val sys = sysRec
        val mic = micRec
        val sysFifo = Fifo(chunk * 2 * 16)
        val micFifo = Fifo(chunk * 16)
        val tmp = ShortArray(chunk * 2)
        val sysChunk = ShortArray(chunk * 2)
        val micChunk = ShortArray(chunk)
        val mix = ShortArray(chunk * outCh)
        val info = MediaCodec.BufferInfo()
        val sg = cfg.sysGain
        val mg = cfg.micGain
        var k = 0L
        var anchor = 0L
        try {
            sys?.startRecording()
            mic?.startRecording()
            check(sys == null || sys.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            check(mic == null || mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            while (running && muxer.acceptsAudio) {
                var did = false
                if (sys != null) {
                    val n = sys.read(tmp, 0, tmp.size, AudioRecord.READ_NON_BLOCKING)
                    if (n < 0) throw IllegalStateException("System audio read error $n")
                    if (n > 0) { sysFifo.put(tmp, n and 1.inv()); did = true }
                }
                if (mic != null) {
                    val n = mic.read(tmp, 0, chunk, AudioRecord.READ_NON_BLOCKING)
                    if (n < 0) throw IllegalStateException("Microphone read error $n")
                    if (n > 0) { micFifo.put(tmp, n); did = true }
                }
                while (true) {
                    val sf = sysFifo.size / 2
                    val mf = micFifo.size
                    val ready = when {
                        sys != null && mic != null -> (sf >= chunk && mf >= chunk) || max(sf, mf) >= chunk * 4
                        sys != null -> sf >= chunk
                        else -> mf >= chunk
                    }
                    if (!ready) break
                    if (sys != null) sysFifo.take(sysChunk, chunk * 2)
                    if (mic != null) micFifo.take(micChunk, chunk)
                    if (outCh == 2) {
                        for (i in 0 until chunk) {
                            val m = if (mic != null) micChunk[i] * mg / 100 else 0
                            val l = (if (sys != null) sysChunk[2 * i] * sg / 100 else 0) + m
                            val r = (if (sys != null) sysChunk[2 * i + 1] * sg / 100 else 0) + m
                            mix[2 * i] = clamp(l)
                            mix[2 * i + 1] = clamp(r)
                        }
                    } else {
                        for (i in 0 until chunk) mix[i] = clamp(micChunk[i] * mg / 100)
                    }
                    if (!paused) {
                        if (k == 0L) anchor = adjust(nowUs() - chunkUs).coerceAtLeast(0L)
                        val pts = anchor + k * CHUNK * 1_000_000L / rate
                        if (!queueAudio(enc, mix, pts, info)) throw IllegalStateException("AAC input stalled")
                        k++
                    }
                    did = true
                }
                drainAudio(enc, info)
                muxer.poll()
                if (muxer.failed) { fail("Couldn't write to the file (${muxer.error})"); break }
                if (!did) Thread.sleep(4)
            }
            // End of stream
            if (k == 0L || !muxer.acceptsAudio || muxer.failed) return
            val end = anchor + k * CHUNK * 1_000_000L / rate
            if (!queueAudio(enc, null, end, info)) return
            while (System.nanoTime() < stopDeadlineNs && !muxer.failed) {
                if (drainAudio(enc, info)) break
                Thread.sleep(5)
            }
        } catch (e: Exception) {
            if (running && !muxer.abandonAudio()) fail("Audio recording stopped: ${e.message}")
        } finally {
            releaseAudio()
        }
    }

    private fun queueAudio(enc: MediaCodec, data: ShortArray?, pts: Long, info: MediaCodec.BufferInfo): Boolean {
        var tries = 0
        while (tries < 40) {
            val i = enc.dequeueInputBuffer(5_000)
            if (i >= 0) {
                val b = enc.getInputBuffer(i) ?: return false
                b.clear()
                if (data != null) {
                    b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(data)
                    enc.queueInputBuffer(i, 0, data.size * 2, max(0L, pts), 0)
                } else {
                    enc.queueInputBuffer(i, 0, 0, max(0L, pts), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
                return true
            }
            drainAudio(enc, info)
            if (muxer.failed) return false
            tries++
        }
        return false
    }

    /** Pulls finished AAC frames into the muxer. Returns true once end-of-stream was seen. */
    private fun drainAudio(enc: MediaCodec, info: MediaCodec.BufferInfo): Boolean {
        while (true) {
            val i = enc.dequeueOutputBuffer(info, 0)
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                muxer.addTrack(false, enc.outputFormat)
            } else if (i >= 0) {
                val buf = enc.getOutputBuffer(i)
                val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                val config = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (buf != null && info.size > 0 && !config) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    muxer.write(false, buf, info)
                }
                enc.releaseOutputBuffer(i, false)
                if (eos) return true
            }
        }
    }
}
