package com.literec

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.LockSupport

/** AAC input credits and interruptible PCM pacing stay off the codec callback thread. */
internal class RecordingAudio(
    private val cfg: Engine.Cfg,
    private val projection: MediaProjection?,
    private val timestamps: Timestamps,
    private val onError: (String) -> Unit
) {
    fun interface Timestamps { fun fileTime(rawUs: Long): Long }

    companion object {
        const val CHUNK = 1024
    }

    val channels = if (cfg.sys) 2 else 1
    private var playback: AudioRecord? = null
    private var microphone: AudioRecord? = null
    @Volatile private var feeder: Thread? = null
    @Volatile private var micReader: Thread? = null
    @Volatile private var finishing = false
    @Volatile private var disabled = false

    private val credits = InputCredits()
    private val dual = cfg.sys && cfg.mic
    private val systemPcm = if (dual) ShortArray(CHUNK * 2) else null
    private val micPcm = if (dual) ShortArray(CHUNK) else null
    private val micMix = if (dual) ShortArray(CHUNK) else null
    private val micQueue = if (dual) MicQueue() else null

    @SuppressLint("MissingPermission")
    fun prepare() {
        if (cfg.sys) {
            check(Build.VERSION.SDK_INT >= 29)
            playback = playbackRecord(checkNotNull(projection))
        }
        if (cfg.mic) microphone = recordBuilder(false).setAudioSource(MediaRecorder.AudioSource.MIC).build()
        check(playback == null || playback?.state == AudioRecord.STATE_INITIALIZED)
        check(microphone == null || microphone?.state == AudioRecord.STATE_INITIALIZED)
    }

    @android.annotation.TargetApi(29)
    @SuppressLint("MissingPermission")
    private fun playbackRecord(projection: MediaProjection): AudioRecord {
        val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        return recordBuilder(true).setAudioPlaybackCaptureConfig(capture).build()
    }

    @SuppressLint("MissingPermission")
    private fun recordBuilder(stereo: Boolean): AudioRecord.Builder {
        val mask = if (stereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(cfg.rate, mask, pcm)
        val format = AudioFormat.Builder().setChannelMask(mask).setEncoding(pcm).setSampleRate(cfg.rate).build()
        return AudioRecord.Builder().setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minimum * 4, CHUNK * if (stereo) 32 else 16))
    }

    fun start(codec: MediaCodec) {
        if (disabled) return
        microphone?.startRecording()
        playback?.startRecording()
        check(playback == null || playback?.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        check(microphone == null || microphone?.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        if (dual) {
            micReader = Thread(::readMicrophone, "QingLuMicrophone")
            micReader?.start()
        }
        feeder = Thread({ feed(codec) }, "QingLuAudioInput")
        feeder?.start()
    }

    fun offer(index: Int) {
        if (!credits.offer(index)) problem("AAC input queue overflow")
    }

    fun disable() {
        disabled = true
        credits.close()
        wakeReaders()
    }

    fun endInput() {
        finishing = true
        wakeReaders()
    }

    private fun wakeReaders() {
        feeder?.let(LockSupport::unpark)
        micReader?.let(LockSupport::unpark)
    }

    fun close() {
        endInput()
        disable()
        awaitCleanup { feeder?.join() }
        awaitCleanup { micReader?.join() }
        stop(playback)
        stop(microphone)
        release(playback)
        release(microphone)
        feeder = null
        micReader = null
        playback = null
        microphone = null
    }

    private fun stop(record: AudioRecord?) {
        try {
            if (record?.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
        } catch (_: RuntimeException) { }
    }

    private fun release(record: AudioRecord?) {
        try { record?.release() } catch (_: RuntimeException) { }
    }

    private fun problem(message: String) {
        if (!finishing && !disabled) {
            disable()
            onError(message)
        }
    }

    private fun nowUs() = System.nanoTime() / 1_000L

    private fun feed(codec: MediaCodec) {
        val frameBytes = channels * 2
        val source = checkNotNull(playback ?: microphone)
        val gain = if (cfg.sys) cfg.sysGain else cfg.micGain
        var framesWritten = 0L
        var baseUs = 0L
        var endPts = 0L
        var timelineOffset = Long.MIN_VALUE
        val pace = ReadPace()
        try {
            prioritizeAudio()
            while (!disabled) {
                val index = credits.take()
                if (index < 0 || disabled) break
                val buffer = checkNotNull(codec.getInputBuffer(index)).order(ByteOrder.nativeOrder())
                val framesPerRead = minOf(CHUNK, buffer.capacity() / frameBytes)
                check(framesPerRead > 0)
                // Keep this slot through pauses and discard samples at the device cadence.
                while (!disabled) {
                    if (finishing) {
                        codec.queueInputBuffer(index, 0, 0, endPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        return
                    }
                    if (!pace.await(framesPerRead)) continue
                    val begin = nowUs()
                    buffer.clear()
                    val count = if (dual) readAndMix(source, buffer, framesPerRead) else
                        source.read(buffer, framesPerRead * frameBytes, AudioRecord.READ_NON_BLOCKING)
                    if (finishing || disabled) continue
                    if (count < 0) {
                        problem("AudioRecord read returned $count")
                        return
                    }
                    val frames = count / frameBytes
                    if (frames == 0) continue
                    val end = nowUs()
                    val mappedStart = timestamps.fileTime(minOf(begin, end - micros(frames.toLong())))
                    val mappedEnd = timestamps.fileTime(end)
                    if (mappedStart < 0 || mappedEnd < 0) continue
                    val offset = end - mappedEnd
                    if (timelineOffset != offset) {
                        val nominalStart = mappedEnd - micros(frames.toLong())
                        baseUs = maxOf(endPts, nominalStart)
                        framesWritten = 0L
                        timelineOffset = offset
                    }
                    if (!dual && gain != 100) applyGain(buffer, frames * channels, gain)
                    val pts = baseUs + micros(framesWritten)
                    codec.queueInputBuffer(index, 0, frames * frameBytes, pts, 0)
                    framesWritten += frames
                    endPts = baseUs + micros(framesWritten)
                    break
                }
            }
        } catch (e: Exception) {
            problem(e.message ?: e.javaClass.simpleName)
        } finally {
            stop(playback)
            stop(microphone)
        }
    }

    private fun micros(frames: Long) = frames * 1_000_000L / cfg.rate

    private fun applyGain(buffer: ByteBuffer, samples: Int, gain: Int) {
        for (sample in 0 until samples) {
            val offset = sample * 2
            buffer.putShort(offset, clip(buffer.getShort(offset) * gain / 100))
        }
    }

    private fun readAndMix(source: AudioRecord, buffer: ByteBuffer, frames: Int): Int {
        val system = checkNotNull(systemPcm)
        val mic = checkNotNull(micMix)
        val count = source.read(system, 0, frames * 2, AudioRecord.READ_NON_BLOCKING)
        if (count <= 0) return count
        val captured = count / 2
        checkNotNull(micQueue).take(mic, captured)
        for (i in 0 until captured) {
            val sample = mic[i] * cfg.micGain / 100
            buffer.putShort(clip(system[i * 2] * cfg.sysGain / 100 + sample))
            buffer.putShort(clip(system[i * 2 + 1] * cfg.sysGain / 100 + sample))
        }
        return captured * 4
    }

    private fun readMicrophone() {
        val record = checkNotNull(microphone)
        val pcm = checkNotNull(micPcm)
        val queue = checkNotNull(micQueue)
        val pace = ReadPace()
        try {
            prioritizeAudio()
            while (pace.await(pcm.size)) {
                val n = record.read(pcm, 0, pcm.size, AudioRecord.READ_NON_BLOCKING)
                if (n < 0) {
                    problem("Microphone read returned $n")
                    return
                }
                if (n > 0) queue.put(pcm, n)
            }
        } catch (e: Exception) {
            problem(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun clip(v: Int): Short = v.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

    private fun prioritizeAudio() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) } catch (_: SecurityException) { }
    }

    private inner class ReadPace {
        private var deadline = System.nanoTime()

        fun await(frames: Int): Boolean {
            val interval = frames * 1_000_000_000L / cfg.rate
            deadline = maxOf(System.nanoTime(), deadline + interval)
            while (!finishing && !disabled) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return true
                LockSupport.parkNanos(remaining)
            }
            return false
        }
    }

    private class InputCredits {
        private val monitor = Object()
        private val slots = IntArray(64)
        private var head = 0
        private var size = 0
        private var closed = false

        fun offer(value: Int): Boolean = synchronized(monitor) {
            if (closed) return true
            if (size == slots.size) return false
            slots[(head + size) % slots.size] = value
            size++
            monitor.notify()
            true
        }

        fun take(): Int = synchronized(monitor) {
            while (size == 0 && !closed) monitor.wait()
            if (closed) return -1
            val value = slots[head]
            head = (head + 1) % slots.size
            size--
            value
        }

        fun close() {
            synchronized(monitor) {
                closed = true
                monitor.notify()
            }
        }
    }

    internal class MicQueue {
        private val data = ShortArray(CHUNK * 4)
        private var read = 0
        private var size = 0

        @Synchronized fun put(source: ShortArray, count: Int) {
            val excess = (size + count - data.size).coerceAtLeast(0)
            read = (read + excess) % data.size
            size -= excess
            val tail = (read + size) % data.size
            val first = minOf(count, data.size - tail)
            System.arraycopy(source, 0, data, tail, first)
            System.arraycopy(source, first, data, 0, count - first)
            size += count
        }

        fun take(destination: ShortArray, requested: Int) {
            val count = synchronized(this) {
                val available = minOf(requested, size)
                val first = minOf(available, data.size - read)
                System.arraycopy(data, read, destination, 0, first)
                System.arraycopy(data, 0, destination, first, available - first)
                read = (read + available) % data.size
                size -= available
                available
            }
            java.util.Arrays.fill(destination, count, requested, 0.toShort())
        }
    }
}
