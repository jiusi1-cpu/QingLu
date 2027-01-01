package com.literec

import kotlin.math.abs

/**
 * Clock-domain-independent monotonic timeline calculator for video and audio tracks.
 *
 * Each track anchors independently to its own first valid raw sample (`videoOriginRawUs` /
 * `audioOriginRawUs`) and subtracts only relative paused durations (`(resumeUs - pauseUs)`),
 * completely decoupling `MediaMuxer` timestamps from hardware codec clock domains
 * (`CLOCK_MONOTONIC`, `CLOCK_BOOTTIME`, or `0`-based driver timestamps).
 */
class RecordingTimeline(
    private val driftCorrectionThresholdUs: Long = DEFAULT_DRIFT_THRESHOLD_US
) {
    companion object {
        const val DROP_PTS = -1L
        const val DEFAULT_DRIFT_THRESHOLD_US = 45_000L
    }

    private val lock = Any()
    private var sessionStartUs = -1L
    private var pauseStartUs = -1L
    private var totalPausedUs = 0L
    private var lastResumeUs = 0L
    private var awaitingVideoKeyframe = true

    private var videoOriginRawUs = Long.MIN_VALUE
    private var videoOriginMonoUs = Long.MIN_VALUE
    private var videoPausedUs = 0L
    private var hasResumedSinceVideoOrigin = false
    private var lastVideoPtsUs = -1L

    private var audioOriginRawUs = Long.MIN_VALUE
    private var audioOriginMonoUs = Long.MIN_VALUE
    private var audioPausedUs = 0L
    private var hasResumedSinceAudioOrigin = false
    private var lastAudioPtsUs = -1L
    private var audioExpectedNextPtsUs = -1L

    val isPaused: Boolean
        get() = synchronized(lock) { pauseStartUs >= 0L }

    val accumulatedPausedUs: Long
        get() = synchronized(lock) { totalPausedUs }

    fun start(nowMonotonicUs: Long) {
        synchronized(lock) {
            sessionStartUs = nowMonotonicUs
            pauseStartUs = -1L
            totalPausedUs = 0L
            lastResumeUs = nowMonotonicUs
            awaitingVideoKeyframe = true

            videoOriginRawUs = Long.MIN_VALUE
            videoOriginMonoUs = Long.MIN_VALUE
            videoPausedUs = 0L
            hasResumedSinceVideoOrigin = false
            lastVideoPtsUs = -1L

            audioOriginRawUs = Long.MIN_VALUE
            audioOriginMonoUs = Long.MIN_VALUE
            audioPausedUs = 0L
            hasResumedSinceAudioOrigin = false
            lastAudioPtsUs = -1L
            audioExpectedNextPtsUs = -1L
        }
    }

    fun pause(nowMonotonicUs: Long): Boolean = synchronized(lock) {
        if (pauseStartUs >= 0L) return false
        pauseStartUs = nowMonotonicUs
        audioExpectedNextPtsUs = -1L
        true
    }

    fun resume(nowMonotonicUs: Long): Boolean = synchronized(lock) {
        if (pauseStartUs < 0L) return false
        val pausedDuration = (nowMonotonicUs - pauseStartUs).coerceAtLeast(0L)
        totalPausedUs += pausedDuration
        if (videoOriginRawUs != Long.MIN_VALUE) {
            videoPausedUs += pausedDuration
            hasResumedSinceVideoOrigin = true
        }
        if (audioOriginRawUs != Long.MIN_VALUE) {
            audioPausedUs += pausedDuration
            hasResumedSinceAudioOrigin = true
        }
        pauseStartUs = -1L
        lastResumeUs = nowMonotonicUs
        awaitingVideoKeyframe = true
        audioExpectedNextPtsUs = -1L
        true
    }

    fun elapsedActiveUs(nowMonotonicUs: Long): Long = synchronized(lock) {
        if (sessionStartUs < 0L) return 0L
        val effectiveNow = if (pauseStartUs >= 0L) pauseStartUs else nowMonotonicUs
        (effectiveNow - sessionStartUs - totalPausedUs).coerceAtLeast(0L)
    }

    /**
     * Maps a video encoder output buffer timestamp into the video track's own 0-based active timeline.
     * Never subtracts `nowMonotonicUs` from `rawCodecPtsUs`; uses purely relative within-domain deltas.
     */
    fun mapVideoPts(rawCodecPtsUs: Long, nowMonotonicUs: Long, isKeyFrame: Boolean): Long = synchronized(lock) {
        if (pauseStartUs >= 0L) return DROP_PTS

        if (videoOriginRawUs != Long.MIN_VALUE && hasResumedSinceVideoOrigin && videoOriginMonoUs != Long.MIN_VALUE) {
            val relRawDeltaUs = rawCodecPtsUs - videoOriginRawUs
            val minPostResumeRelUs = lastResumeUs - videoOriginMonoUs
            if (relRawDeltaUs < minPostResumeRelUs) return DROP_PTS
        }

        if (awaitingVideoKeyframe) {
            if (!isKeyFrame) return DROP_PTS
            awaitingVideoKeyframe = false
        }

        if (videoOriginRawUs == Long.MIN_VALUE) {
            videoOriginRawUs = rawCodecPtsUs
            videoOriginMonoUs = nowMonotonicUs
        }

        val adjustedPts = ((rawCodecPtsUs - videoOriginRawUs) - videoPausedUs).coerceAtLeast(0L)
        val strictlyIncreasingPts = if (lastVideoPtsUs < 0L) {
            adjustedPts
        } else {
            maxOf(adjustedPts, lastVideoPtsUs + 1L)
        }
        lastVideoPtsUs = strictlyIncreasingPts
        strictlyIncreasingPts
    }

    /**
     * Maps a captured PCM audio chunk into the audio track's own 0-based active timeline.
     * Maintains sample-accurate pacing within contiguous runs while re-anchoring when drift exceeds threshold.
     */
    fun mapAudioPts(captureEndMonotonicUs: Long, frames: Int, sampleRate: Int): Long = synchronized(lock) {
        if (pauseStartUs >= 0L || frames <= 0 || sampleRate <= 0) return DROP_PTS
        val chunkDurationUs = frames * 1_000_000L / sampleRate
        val rawCaptureStartUs = captureEndMonotonicUs - chunkDurationUs

        if (audioOriginRawUs != Long.MIN_VALUE && hasResumedSinceAudioOrigin && audioOriginMonoUs != Long.MIN_VALUE) {
            val relAudioDeltaUs = rawCaptureStartUs - audioOriginRawUs
            val minPostResumeRelUs = lastResumeUs - audioOriginMonoUs
            if (relAudioDeltaUs < minPostResumeRelUs) return DROP_PTS
        }

        if (audioOriginRawUs == Long.MIN_VALUE) {
            audioOriginRawUs = rawCaptureStartUs
            audioOriginMonoUs = rawCaptureStartUs
        }

        val clockPtsUs = ((rawCaptureStartUs - audioOriginRawUs) - audioPausedUs).coerceAtLeast(0L)

        val candidatePts = if (audioExpectedNextPtsUs < 0L ||
            abs(clockPtsUs - audioExpectedNextPtsUs) > driftCorrectionThresholdUs
        ) {
            clockPtsUs
        } else {
            audioExpectedNextPtsUs
        }

        val strictlyIncreasingPts = if (lastAudioPtsUs < 0L) {
            candidatePts
        } else {
            maxOf(candidatePts, lastAudioPtsUs + 1L)
        }
        lastAudioPtsUs = strictlyIncreasingPts
        audioExpectedNextPtsUs = strictlyIncreasingPts + chunkDurationUs.coerceAtLeast(1L)
        strictlyIncreasingPts
    }

    /** Guards encoded audio output buffers against late post-pause emissions or negative timestamps. */
    fun filterEncodedAudioOutputPts(encodedPtsUs: Long): Long = synchronized(lock) {
        if (pauseStartUs >= 0L || encodedPtsUs < 0L) return DROP_PTS
        encodedPtsUs
    }
}
