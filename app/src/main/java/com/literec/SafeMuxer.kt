package com.literec

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.nio.ByteBuffer

/** Publishes tracks only after they have an encoded sample. All muxer calls use this monitor. */
class SafeMuxer(
    private val mm: MediaMuxer,
    private val videoRequired: Boolean,
    private val audioRequested: Boolean,
    private val onAudioOmitted: () -> Unit
) {
    private companion object {
        const val VIDEO = 0
        const val AUDIO = 1
        const val AUDIO_GRACE_NS = 1_500_000_000L
        const val FIRST_SAMPLE_TIMEOUT_NS = 8_000_000_000L
        const val MAX_PENDING_BYTES = 16 * 1024 * 1024
    }

    private class Pending(val track: Int, val data: ByteArray, val pts: Long, val flags: Int)

    private val primary = if (videoRequired) VIDEO else AUDIO
    private val formats = arrayOfNulls<MediaFormat>(2)
    private val index = intArrayOf(-1, -1)
    private val ready = BooleanArray(2)
    private val writes = LongArray(2)
    private val last = longArrayOf(-1, -1)
    private val pending = ArrayList<Pending>()
    private val bi = MediaCodec.BufferInfo()
    private var pendingBytes = 0
    private var captureStartedNs: Long? = null
    private var firstVideoNs = 0L
    @Volatile private var audioOmitted = false
    val acceptsAudio: Boolean get() = audioRequested && !audioOmitted
    private var started = false
    private var finished = false
    private var saved = false

    @Volatile var failed = false
        private set
    @Volatile var error = ""
        private set
    @Volatile var firstPtsUs = 0L
        private set

    @Synchronized fun startClock() {
        captureStartedNs = System.nanoTime()
    }

    @Synchronized fun addTrack(video: Boolean, format: MediaFormat) {
        if (finished || failed || started) return
        val track = if (video) VIDEO else AUDIO
        if (formats[track] == null) formats[track] = format
    }

    @Synchronized fun abandonAudio(): Boolean {
        if (!videoRequired || failed || finished || (started && index[AUDIO] >= 0)) return false
        if (!audioOmitted && audioRequested) {
            audioOmitted = true
            onAudioOmitted()
        }
        if (!started) startIfReady(force = true)
        return true
    }

    @Synchronized fun poll() {
        if (finished || failed || started) return
        val now = System.nanoTime()
        val begin = captureStartedNs ?: return
        if (!ready[primary] && now - begin >= FIRST_SAMPLE_TIMEOUT_NS) {
            reject("Encoder produced no playable first sample")
        } else if (videoRequired && ready[VIDEO] && now - firstVideoNs >= AUDIO_GRACE_NS) {
            startIfReady(force = true)
        }
    }

    @Synchronized fun write(video: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (failed || finished || info.size <= 0) return
        val track = if (video) VIDEO else AUDIO
        if ((video && !videoRequired) || (!video && (!audioRequested || audioOmitted))) return
        if (!started) {
            if (formats[track] == null) return
            if (video && !ready[VIDEO] && (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) return
            if (info.size > MAX_PENDING_BYTES - pendingBytes) startIfReady(force = true)
            if (failed) return
            if (!started) {
                if (info.size > MAX_PENDING_BYTES - pendingBytes || info.size > buf.remaining()) {
                    reject("Encoded startup buffer exceeded its limit")
                    return
                }
                val bytes = ByteArray(info.size)
                buf.duplicate().get(bytes)
                pending.add(Pending(track, bytes, info.presentationTimeUs, info.flags))
                pendingBytes += bytes.size
                if (video && !ready[VIDEO]) firstVideoNs = System.nanoTime()
                ready[track] = true
                startIfReady(force = false)
                return
            }
        }
        put(track, buf, info.presentationTimeUs, info.flags)
    }

    private fun startIfReady(force: Boolean) {
        if (started || failed || !ready[primary]) return
        val keepAudio = audioRequested && !audioOmitted && ready[AUDIO]
        if (videoRequired && audioRequested && !keepAudio && !force && !audioOmitted) return
        try {
            if (videoRequired) index[VIDEO] = mm.addTrack(checkNotNull(formats[VIDEO]))
            if (keepAudio) index[AUDIO] = mm.addTrack(checkNotNull(formats[AUDIO]))
            mm.start()
            started = true
            if (videoRequired && audioRequested && !keepAudio && !audioOmitted) {
                audioOmitted = true
                onAudioOmitted()
            }
            for (p in pending) {
                if (failed) break
                put(p.track, ByteBuffer.wrap(p.data), p.pts, p.flags)
            }
        } catch (e: RuntimeException) {
            reject(e.message ?: e.javaClass.simpleName)
        } finally {
            pending.clear()
            pendingBytes = 0
        }
    }

    private fun put(track: Int, buf: ByteBuffer, pts: Long, flags: Int) {
        if (index[track] < 0 || failed) return
        val time = maxOf(pts, last[track] + 1)
        bi.set(buf.position(), buf.remaining(), time, flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
        try {
            mm.writeSampleData(index[track], buf, bi)
            if (writes[VIDEO] + writes[AUDIO] == 0L || time < firstPtsUs) firstPtsUs = time
            writes[track]++
            last[track] = time
        } catch (e: RuntimeException) {
            // A write failure can leave the writer in an indeterminate state.
            reject(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun reject(message: String) {
        error = message
        failed = true
    }

    /** A failed write can still leave a valid prefix. The caller validates it before publishing. */
    @Synchronized fun finish(): Boolean {
        if (finished) return saved
        try {
            startIfReady(force = true)
            if (started) {
                mm.stop()
                saved = writes[primary] > 0L && index.indices.all { index[it] < 0 || writes[it] > 0L }
            }
        } catch (e: RuntimeException) {
            reject(e.message ?: e.javaClass.simpleName)
            saved = false
        } finally {
            finished = true
            pending.clear()
            pendingBytes = 0
            try { mm.release() } catch (_: RuntimeException) { }
        }
        return saved
    }
}
