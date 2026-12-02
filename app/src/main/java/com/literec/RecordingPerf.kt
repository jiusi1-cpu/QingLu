package com.literec

import android.os.Debug
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLongArray

/** Created only in debug builds. Each hot-path counter has one owning thread. */
internal class RecordingPerf {
    enum class Phase(val key: String) {
        START_REQUESTED("start_requested_ns"), FIRST_SAMPLE("first_sample_ns"), RECORDING("recording_ns"),
        STOP_REQUESTED("stop_requested_ns"), SAVING("saving_ns"), VIDEO_EOS("video_eos_ns"),
        AUDIO_EOS("audio_eos_ns"), PRODUCERS_CLOSED("producers_closed_ns"), MUXER_CLOSE_START("muxer_close_start_ns"),
        MUXER_STOP("muxer_stop_ns"), MUXER_RELEASE("muxer_release_ns"), VERIFIED("verified_ns"),
        PUBLISHED("published_ns"), SIDECAR("sidecar_ns"), COMPLETED("completed_ns")
    }

    enum class SaveStep(val key: String) {
        COPY("copy_ns"), VERIFY("verify_destination_ns"), PUBLISH("publish_io_ns"),
        SCAN("gallery_scan_ns"), RECOVERY("recovery_ns")
    }

    class Track {
        @Volatile var codecSamples = 0L
        @Volatile var queuedSamples = 0L
        @Volatile var writtenSamples = 0L
        @Volatile var maxQueueSlots = 0L
        @Volatile var maxQueueBytes = 0L
        @Volatile var maxWriteNs = 0L
        @Volatile var poolSlotDrops = 0L
        @Volatile var poolByteDrops = 0L
        @Volatile var poolInvalidDrops = 0L
        @Volatile var waitingKeyDrops = 0L
        @Volatile var timelineFiltered = 0L
        @Volatile var unavailableDrops = 0L
        @Volatile var ptsGapCount = 0L
        private var previousPtsUs = -1L
        private var previousEpochUs = -1L

        fun queued(slots: Long, bytes: Long) {
            queuedSamples++
            maxQueueSlots = maxOf(maxQueueSlots, slots)
            maxQueueBytes = maxOf(maxQueueBytes, bytes)
        }

        fun observeVideoPts(ptsUs: Long, epochUs: Long, fps: Int) {
            if (previousEpochUs == epochUs && previousPtsUs >= 0 && ptsUs > previousPtsUs &&
                (ptsUs - previousPtsUs) * fps > 1_500_000L) ptsGapCount++
            previousEpochUs = epochUs
            previousPtsUs = ptsUs
        }

        fun appendTo(result: StringBuilder, prefix: String) = with(result) {
            field("${prefix}_codec_samples", codecSamples)
            field("${prefix}_queued_samples", queuedSamples)
            field("${prefix}_written_samples", writtenSamples)
            field("${prefix}_max_queue_slots", maxQueueSlots)
            field("${prefix}_max_queue_bytes", maxQueueBytes)
            field("${prefix}_max_write_ns", maxWriteNs)
            field("${prefix}_pool_slot_drops", poolSlotDrops)
            field("${prefix}_pool_byte_drops", poolByteDrops)
            field("${prefix}_pool_invalid_drops", poolInvalidDrops)
            field("${prefix}_waiting_key_drops", waitingKeyDrops)
            field("${prefix}_timeline_filtered", timelineFiltered)
            field("${prefix}_unavailable_drops", unavailableDrops)
            field("${prefix}_pts_gap_count", ptsGapCount)
        }
    }

    val video = Track()
    val audio = Track()
    private val sessionNs = SystemClock.elapsedRealtimeNanos()
    private val marks = AtomicLongArray(Phase.entries.size)
    private val saveTimes = AtomicLongArray(SaveStep.entries.size)
    private val allocatedBefore = runtime("art.gc.bytes-allocated")
    private val gcCountBefore = runtime("art.gc.gc-count")
    private val gcMsBefore = runtime("art.gc.gc-time")
    @Volatile private var captureSize = 0L
    @Volatile private var captureResizeCount = 0L

    fun mark(phase: Phase) {
        marks.compareAndSet(phase.ordinal, 0, SystemClock.elapsedRealtimeNanos())
    }

    fun addSaveTime(step: SaveStep, ns: Long) {
        saveTimes.addAndGet(step.ordinal, ns)
    }

    fun noteCaptureSize(width: Int, height: Int) {
        val current = (width.toLong() shl 32) or height.toLong()
        if (current != captureSize) {
            if (captureSize != 0L) captureResizeCount++
            captureSize = current
        }
    }

    fun report(): String = buildString {
        append("session_ns=").append(sessionNs)
        for (phase in Phase.entries) field(phase.key, marks.get(phase.ordinal))
        for (step in SaveStep.entries) field(step.key, saveTimes.get(step.ordinal))
        field("art_allocated_bytes", delta("art.gc.bytes-allocated", allocatedBefore))
        field("art_gc_count", delta("art.gc.gc-count", gcCountBefore))
        field("art_gc_ms", delta("art.gc.gc-time", gcMsBefore))
        val size = captureSize
        field("capture_width", size ushr 32)
        field("capture_height", size and 0xffff_ffffL)
        field("capture_resize_count", captureResizeCount)
        video.appendTo(this, "v")
        audio.appendTo(this, "a")
    }

    private fun runtime(key: String): Long? = Debug.getRuntimeStat(key)?.toLongOrNull()

    private fun delta(key: String, before: Long?): Long {
        val now = runtime(key)
        return if (before != null && now != null && now >= before) now - before else -1L
    }
}

private fun StringBuilder.field(key: String, value: Long) {
    append(' ').append(key).append('=').append(value)
}

internal inline fun <T> RecordingPerf?.measureSave(step: RecordingPerf.SaveStep, action: () -> T): T {
    if (this == null) return action()
    val start = System.nanoTime()
    return try { action() } finally { addSaveTime(step, System.nanoTime() - start) }
}
