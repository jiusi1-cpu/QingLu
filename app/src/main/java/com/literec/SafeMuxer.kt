package com.literec

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Process
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** One codec producer per track. The background writer exclusively owns the MP4 muxer. */
class SafeMuxer(
    private val newMuxer: () -> MediaMuxer,
    private val videoRequired: Boolean,
    private val audioRequested: Boolean,
    private val onAudioOmitted: () -> Unit,
    private val onFailure: (String) -> Unit
) {
    private companion object {
        const val VIDEO = 0
        const val AUDIO = 1
        const val AUDIO_PENDING = 0
        const val AUDIO_OMITTED = 1
        const val AUDIO_COMMITTED = 2
        const val AUDIO_GRACE_NS = 1_500_000_000L
        const val FIRST_SAMPLE_TIMEOUT_NS = 8_000_000_000L
        const val SYNC_REQUEST_INTERVAL_NS = 750_000_000L
        const val MIN_VIDEO_BYTES = 1024 * 1024
        const val MAX_VIDEO_BYTES = 4 * 1024 * 1024
        const val AUDIO_BYTES = 128 * 1024
    }

    @Volatile private var videoPool: EncodedSamplePool? = null
    @Volatile private var audioPool: EncodedSamplePool? = null
    private val audio = AtomicInteger(AUDIO_PENDING)
    private val videoFormat = AtomicReference<MediaFormat>()
    private val audioFormat = AtomicReference<MediaFormat>()
    private val primary = if (videoRequired) VIDEO else AUDIO
    private val index = intArrayOf(-1, -1)
    private val writes = LongArray(2)
    private val last = longArrayOf(-1, -1)
    private val sampleInfo = MediaCodec.BufferInfo()
    private var started = false
    private var saved = false
    private var audioOmissionReported = false
    private var firstVideoNs = 0L

    // Keep the prediction chain intact. Only a successfully queued keyframe ends recovery.
    private var waitingForVideoKey = true
    private var lastSyncRequestNs = 0L
    @Volatile private var captureStartedNs = 0L
    @Volatile private var closing = false
    @Volatile var failed = false
        private set
    @Volatile var error = ""
        private set
    @Volatile var firstPtsUs = 0L
        private set

    private val writer = Thread(::runWriter, "MuxerWriterThread")

    val acceptsAudio: Boolean
        get() = audioRequested && audio.get() != AUDIO_OMITTED && !failed && !closing

    @Synchronized fun startClock(videoBitrate: Int = 0) {
        check(!closing && writer.state == Thread.State.NEW)
        // A bitrate in bits/s divided by ten covers roughly 800 ms of compressed video.
        val videoBytes = (videoBitrate / 10).coerceIn(MIN_VIDEO_BYTES, MAX_VIDEO_BYTES)
        val video = if (videoRequired) EncodedSamplePool(videoBytes, 192) else null
        val sound = if (acceptsAudio) EncodedSamplePool(AUDIO_BYTES, 128) else null
        videoPool = video
        audioPool = sound
        captureStartedNs = System.nanoTime()
        writer.start()
    }

    fun addTrack(video: Boolean, format: MediaFormat) {
        if (closing || failed || (!video && !acceptsAudio)) return
        val target = if (video) videoFormat else audioFormat
        if (!target.compareAndSet(null, format)) return
        // A format callback may overlap a writer failure or an audio-only omission.
        if (closing || failed || (!video && !acceptsAudio)) target.compareAndSet(format, null)
        else LockSupport.unpark(writer)
    }

    fun abandonAudio(): Boolean {
        if (!videoRequired || failed || closing) return false
        if (!audioRequested) return true
        val omitted = audio.compareAndSet(AUDIO_PENDING, AUDIO_OMITTED)
        if (omitted) LockSupport.unpark(writer)
        return omitted || audio.get() == AUDIO_OMITTED
    }

    /** Copies compressed data into a bounded pool. True requests a new video sync frame. */
    fun write(video: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo,
              ptsUs: Long = info.presentationTimeUs): Boolean {
        if (failed || closing || info.size <= 0 || info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            return false
        }
        if (!video) {
            if (acceptsAudio && audioFormat.get() != null &&
                audioPool?.offer(buf, info.offset, info.size, ptsUs, info.flags) == true) {
                LockSupport.unpark(writer)
            }
            return false
        }

        val pool = videoPool ?: return false
        if (videoFormat.get() == null) return false
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if ((!waitingForVideoKey || key) && pool.offer(buf, info.offset, info.size, ptsUs, info.flags)) {
            waitingForVideoKey = false
            LockSupport.unpark(writer)
            return false
        }
        waitingForVideoKey = true
        val now = System.nanoTime()
        if (lastSyncRequestNs != 0L && now - lastSyncRequestNs < SYNC_REQUEST_INTERVAL_NS) return false
        lastSyncRequestNs = now
        return true
    }

    private fun runWriter() {
        var muxer: MediaMuxer? = null
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val output = newMuxer()
            muxer = output
            while (!failed) {
                reportAudioOmission()
                if (!started) {
                    val waitNs = startOrWait(output)
                    if (!started) {
                        if (closing || failed) break
                        if (waitNs == Long.MAX_VALUE) LockSupport.park() else LockSupport.parkNanos(waitNs)
                        continue
                    }
                    reportAudioOmission()
                }

                val videos = videoPool
                val sound = audioPool
                val video = videos?.peek()
                val audioSample = sound?.peek()
                if (video == null && audioSample == null) {
                    if (closing) break
                    LockSupport.park()
                } else if (video != null && (audioSample == null || video.ptsUs <= audioSample.ptsUs)) {
                    writeSample(output, VIDEO, checkNotNull(videos), video)
                } else {
                    writeSample(output, AUDIO, checkNotNull(sound), checkNotNull(audioSample))
                }
            }
        } catch (e: Exception) {
            reject(e.message ?: e.javaClass.simpleName)
        } finally {
            try {
                if (muxer != null) closeMuxer(muxer)
            } finally {
                detachBuffers()
            }
        }
    }

    private fun startOrWait(muxer: MediaMuxer): Long {
        val now = System.nanoTime()
        val videoReady = videoPool?.peek() != null
        val audioReady = audioPool?.peek() != null
        if (!(if (videoRequired) videoReady else audioReady)) {
            val start = captureStartedNs
            if (start == 0L || closing) return Long.MAX_VALUE
            val left = FIRST_SAMPLE_TIMEOUT_NS - (now - start)
            if (left <= 0L) reject("Encoder produced no playable first sample")
            return left
        }

        if (videoRequired && audioRequested && !audioReady && audio.get() == AUDIO_PENDING) {
            if (firstVideoNs == 0L) firstVideoNs = now
            val left = AUDIO_GRACE_NS - (now - firstVideoNs)
            if (!closing && left > 0L) return left
            audio.compareAndSet(AUDIO_PENDING, AUDIO_OMITTED)
        }
        val keepAudio = audioReady && audio.compareAndSet(AUDIO_PENDING, AUDIO_COMMITTED)
        if (videoRequired) index[VIDEO] = muxer.addTrack(checkNotNull(videoFormat.get()))
        if (keepAudio) index[AUDIO] = muxer.addTrack(checkNotNull(audioFormat.get()))
        muxer.start()
        started = true
        return 0
    }

    private fun reportAudioOmission() {
        if (audioRequested && audio.get() == AUDIO_OMITTED && !audioOmissionReported) {
            audioOmissionReported = true
            audioPool = null
            audioFormat.set(null)
            onAudioOmitted()
        }
    }

    private fun writeSample(muxer: MediaMuxer, track: Int, pool: EncodedSamplePool, sample: EncodedSamplePool.Sample) {
        try {
            if (index[track] < 0) return
            val time = maxOf(sample.ptsUs, last[track] + 1)
            sampleInfo.set(sample.offset, sample.size, time, sample.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
            muxer.writeSampleData(index[track], pool.buffer(sample), sampleInfo)
            if (writes[VIDEO] + writes[AUDIO] == 0L || time < firstPtsUs) firstPtsUs = time
            writes[track]++
            last[track] = time
        } finally {
            pool.recycle(sample)
        }
    }

    private fun reject(message: String) {
        if (failed) return
        error = message
        failed = true
        onFailure(message)
    }

    private fun closeMuxer(muxer: MediaMuxer) {
        try {
            if (started) {
                muxer.stop()
                saved = writes[primary] > 0L && (index[VIDEO] < 0 || writes[VIDEO] > 0L) &&
                    (index[AUDIO] < 0 || writes[AUDIO] > 0L)
            }
        } catch (e: RuntimeException) {
            reject(e.message ?: e.javaClass.simpleName)
        } finally {
            try { muxer.release() } catch (_: RuntimeException) { }
        }
    }

    private fun detachBuffers() {
        videoPool = null
        audioPool = null
        videoFormat.set(null)
        audioFormat.set(null)
    }

    /** Called after producers stop. The output stays open until the writer releases the muxer. */
    fun finish(): Boolean {
        check(Thread.currentThread() !== writer)
        synchronized(this) {
            closing = true
            if (writer.state == Thread.State.NEW) {
                detachBuffers()
                return false
            }
        }
        LockSupport.unpark(writer)
        var interrupted = false
        while (writer.isAlive) {
            try { writer.join() } catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
        return saved
    }
}
