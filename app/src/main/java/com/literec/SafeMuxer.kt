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
class SafeMuxer internal constructor(
    private val newMuxer: () -> MediaMuxer,
    private val videoRequired: Boolean,
    private val audioRequested: Boolean,
    private val onAudioOmitted: () -> Unit,
    private val onFirstPrimarySample: () -> Unit = {},
    private val perf: RecordingPerf? = null,
    private val splitMode: Int = SegmentSplitPolicy.MODE_OFF,
    private val nextSegmentMuxer: (() -> MediaMuxer)? = null,
    private val onRequestVideoSync: () -> Unit = {},
    private val onBytesWrittenCheck: (Long) -> Unit = {},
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
    private var completedSegmentsSaved = false
    private var firstPrimaryReported = false
    private var audioOmissionReported = false
    private var firstVideoNs = 0L
    private var segmentNumber = 1
    private var segmentRotateNs = 0L
    private var segmentFirstPtsUs = -1L
    private var segmentOriginPtsUs = 0L
    private var currentSegmentBytes = 0L
    private var totalWrittenBytes = 0L
    private var lastCheckedBytes = 0L
    private var pendingSplit = false

    // Keep the prediction chain intact. Only a successfully queued keyframe ends recovery.
    @Volatile private var waitingForVideoKey = true
    @Volatile private var lastSyncRequestNs = 0L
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
        val video = if (videoRequired) EncodedSamplePool(videoBytes, 192, perf?.video) else null
        val sound = if (acceptsAudio) EncodedSamplePool(AUDIO_BYTES, 128, perf?.audio) else null
        videoPool = video
        audioPool = sound
        captureStartedNs = System.nanoTime()
        writer.start()
    }

    fun addTrack(video: Boolean, format: MediaFormat) {
        if (closing || failed || (!video && !acceptsAudio)) return
        val target = if (video) videoFormat else audioFormat
        while (true) {
            val current = target.get()
            if (current != null && (started || CodecCsdPolicy.isFormatCsdReady(current))) return
            if (target.compareAndSet(current, format)) break
        }
        // A format callback may overlap a writer failure or an audio-only omission.
        if (closing || failed || (!video && !acceptsAudio)) target.compareAndSet(format, null)
        else LockSupport.unpark(writer)
    }

    /** Preserves BUFFER_FLAG_CODEC_CONFIG (SPS/PPS/VPS/ASC) so csd-0 is never dropped before start(). */
    fun onCodecConfig(video: Boolean, codecOutputFormat: MediaFormat?, configBytes: ByteArray) {
        if (closing || failed || started || configBytes.isEmpty() || (!video && !acceptsAudio)) return
        val target = if (video) videoFormat else audioFormat
        if (codecOutputFormat != null && CodecCsdPolicy.isFormatCsdReady(codecOutputFormat)) {
            addTrack(video, codecOutputFormat)
            return
        }
        val current = target.get()
        if (current != null) {
            val mime = runCatching { current.getString(MediaFormat.KEY_MIME) }.getOrNull()
            if (CodecCsdPolicy.attachCsdIfMissing(current, mime, configBytes)) {
                LockSupport.unpark(writer)
            }
        }
    }

    /** Forces the first post-resume video sample written to MediaMuxer to be a keyframe. */
    fun onVideoPauseOrResume() {
        waitingForVideoKey = true
        lastSyncRequestNs = 0L
    }

    /** Resets pre-start track buffers before MediaMuxer.start() when the 2s zero-frame watchdog switches encoders. */
    fun resetPreStartForEncoderFallback(): Boolean {
        if (closing || failed || started) return false
        videoFormat.set(null)
        waitingForVideoKey = true
        firstVideoNs = 0L
        lastSyncRequestNs = 0L
        captureStartedNs = System.nanoTime()
        val videos = videoPool
        if (videos != null) {
            var s = videos.peek()
            while (s != null) {
                videos.recycle(s)
                s = videos.peek()
            }
        }
        val sound = audioPool
        if (sound != null) {
            var s = sound.peek()
            while (s != null) {
                sound.recycle(s)
                s = sound.peek()
            }
        }
        return true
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
        val stats = if (video) perf?.video else perf?.audio
        if (failed || closing || info.size <= 0 || info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            if (stats != null) stats.unavailableDrops++
            return false
        }
        if (!video) {
            val pool = audioPool
            if (!acceptsAudio || audioFormat.get() == null || pool == null) {
                if (stats != null) stats.unavailableDrops++
            } else if (pool.offer(buf, info.offset, info.size, ptsUs, info.flags)) {
                LockSupport.unpark(writer)
            }
            return false
        }

        val pool = videoPool
        if (pool == null || videoFormat.get() == null) {
            if (stats != null) stats.unavailableDrops++
            return false
        }
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (waitingForVideoKey && !key) {
            if (stats != null) stats.waitingKeyDrops++
        } else if (pool.offer(buf, info.offset, info.size, ptsUs, info.flags)) {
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
            var output = newMuxer()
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
                } else {
                    val pickVideo = video != null && (audioSample == null || video.ptsUs <= audioSample.ptsUs)
                    val track = if (pickVideo) VIDEO else AUDIO
                    val sample = if (pickVideo) checkNotNull(video) else checkNotNull(audioSample)
                    val isKeyFrame = (sample.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                    if (started && nextSegmentMuxer != null && !closing &&
                        SegmentSplitPolicy.shouldCommitSplitAtSample(
                            pendingSplit = pendingSplit,
                            videoRequired = videoRequired,
                            isVideoTrack = track == VIDEO,
                            isKeyFrame = isKeyFrame
                        )
                    ) {
                        closeMuxer(output)
                        muxer = null
                        if (failed) break
                        if (saved) completedSegmentsSaved = true
                        resetSegmentState(nextSegmentOriginPtsUs = sample.ptsUs)
                        output = checkNotNull(nextSegmentMuxer).invoke()
                        muxer = output
                        continue
                    }
                    val pool = if (pickVideo) checkNotNull(videos) else checkNotNull(sound)
                    writeSample(output, track, pool, sample)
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

    private fun resetSegmentState(nextSegmentOriginPtsUs: Long) {
        started = false
        saved = false
        pendingSplit = false
        segmentNumber++
        segmentRotateNs = System.nanoTime()
        segmentFirstPtsUs = nextSegmentOriginPtsUs
        segmentOriginPtsUs = nextSegmentOriginPtsUs
        currentSegmentBytes = 0L
        firstVideoNs = 0L
        index[VIDEO] = -1
        index[AUDIO] = -1
        writes[VIDEO] = 0L
        writes[AUDIO] = 0L
        last[VIDEO] = -1L
        last[AUDIO] = -1L
    }

    private fun startOrWait(muxer: MediaMuxer): Long {
        val now = System.nanoTime()
        val vFmt = videoFormat.get()
        val firstVideo = videoPool?.peek()
        val videoReady = vFmt != null &&
            CodecCsdPolicy.isFormatCsdReady(vFmt) &&
            firstVideo != null &&
            (firstVideo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        val aFmt = audioFormat.get()
        val audioReady = aFmt != null &&
            CodecCsdPolicy.isFormatCsdReady(aFmt) &&
            audioPool?.peek() != null
        if (!(if (videoRequired) videoReady else audioReady)) {
            if (videoRequired && firstVideo != null && (firstVideo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) {
                videoPool?.recycle(firstVideo)
                onRequestVideoSync()
            }
            if (segmentNumber > 1) return Long.MAX_VALUE
            val start = captureStartedNs
            if (start == 0L || closing) return Long.MAX_VALUE
            val left = FIRST_SAMPLE_TIMEOUT_NS - (now - start)
            if (left <= 0L) reject("Encoder produced no playable first sample")
            return left
        }

        val audioState = audio.get()
        if (videoRequired && audioRequested && !audioReady && audioState == AUDIO_PENDING) {
            if (firstVideoNs == 0L) firstVideoNs = now
            val left = AUDIO_GRACE_NS - (now - firstVideoNs)
            if (!closing && left > 0L) return left
            audio.compareAndSet(AUDIO_PENDING, AUDIO_OMITTED)
        } else if (segmentNumber > 1 && videoRequired && audioState == AUDIO_COMMITTED && !audioReady) {
            val left = AUDIO_GRACE_NS - (now - segmentRotateNs)
            if (!closing && left > 0L) return left
        }

        val keepAudio = when (audio.get()) {
            AUDIO_PENDING -> audioReady && audio.compareAndSet(AUDIO_PENDING, AUDIO_COMMITTED)
            AUDIO_COMMITTED -> audioReady
            else -> false
        }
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
            if (track == VIDEO && writes[VIDEO] == 0L && (sample.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) {
                onRequestVideoSync()
                return
            }
            if (segmentFirstPtsUs < 0L) segmentFirstPtsUs = sample.ptsUs
            val rebasedPts = if (segmentNumber > 1) {
                (sample.ptsUs - segmentOriginPtsUs).coerceAtLeast(0L)
            } else {
                sample.ptsUs
            }
            val time = maxOf(rebasedPts, last[track] + 1)
            val outFlags = sample.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME
            sampleInfo.set(sample.offset, sample.size, time, outFlags)
            sampleInfo.offset = sample.offset
            sampleInfo.size = sample.size
            sampleInfo.presentationTimeUs = time
            sampleInfo.flags = outFlags
            val bytes = pool.buffer(sample)
            val stats = if (track == VIDEO) perf?.video else perf?.audio
            val startNs = if (stats != null) System.nanoTime() else 0L
            try {
                muxer.writeSampleData(index[track], bytes, sampleInfo)
            } finally {
                if (stats != null) stats.maxWriteNs = maxOf(stats.maxWriteNs, System.nanoTime() - startNs)
            }
            val firstPrimarySample = !firstPrimaryReported && track == primary && writes[track] == 0L
            if (segmentNumber == 1 && (writes[VIDEO] + writes[AUDIO] == 0L || time < firstPtsUs)) {
                firstPtsUs = time
            }
            writes[track]++
            currentSegmentBytes += sample.size.toLong()
            totalWrittenBytes += sample.size.toLong()
            if (stats != null) stats.writtenSamples++
            last[track] = time
            if (firstPrimarySample) {
                firstPrimaryReported = true
                onFirstPrimarySample()
            }
            if (StorageGuardPolicy.shouldPollAfterWrite(lastCheckedBytes, totalWrittenBytes)) {
                lastCheckedBytes = totalWrittenBytes
                onBytesWrittenCheck(totalWrittenBytes)
            }
            val segmentDurationUs = (sample.ptsUs - segmentFirstPtsUs).coerceAtLeast(0L)
            if (nextSegmentMuxer != null && !pendingSplit && !closing &&
                SegmentSplitPolicy.shouldRequestSplit(splitMode, currentSegmentBytes, segmentDurationUs)
            ) {
                pendingSplit = true
                onRequestVideoSync()
            }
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
        perf?.mark(RecordingPerf.Phase.MUXER_CLOSE_START)
        try {
            if (started) {
                muxer.stop()
                perf?.mark(RecordingPerf.Phase.MUXER_STOP)
                saved = writes[primary] > 0L && (index[VIDEO] < 0 || writes[VIDEO] > 0L) &&
                    (index[AUDIO] < 0 || writes[AUDIO] > 0L)
            }
        } catch (e: RuntimeException) {
            reject(e.message ?: e.javaClass.simpleName)
        } finally {
            try { muxer.release() } catch (_: RuntimeException) { }
            perf?.mark(RecordingPerf.Phase.MUXER_RELEASE)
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
        return saved || (completedSegmentsSaved && !failed)
    }
    val finalSegmentSaved: Boolean
        get() = saved
}
