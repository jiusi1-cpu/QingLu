package com.literec

import kotlin.math.abs

/**
 * Pure monotonic timeline calculator shared by video and audio tracks.
 * Subtracts paused intervals, anchors both tracks to a single monotonic clock base,
 * corrects long-recording audio drift, and guarantees strictly increasing per-track PTS.
 */
class RecordingTimeline(
    private val driftCorrectionThresholdUs: Long = DEFAULT_DRIFT_THRESHOLD_US
) {
    companion object {
        const val DROP_PTS = -1L
        const val DEFAULT_DRIFT_THRESHOLD_US = 45_000L
        private const val CLOCK_SKEW_THRESHOLD_US = 2_000_000L
    }

    private val lock = Any()
    private var sessionStartUs = -1L
    private var baseTimeUs = -1L
    private var pauseStartUs = -1L
    private var totalPausedUs = 0L
    private var lastResumeUs = 0L
    private var awaitingVideoKeyframe = true
    private var videoClockSkewUs = Long.MIN_VALUE

    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L
    private var audioExpectedNextPtsUs = -1L

    val isPaused: Boolean
        get() = synchronized(lock) { pauseStartUs >= 0L }

    val accumulatedPausedUs: Long
        get() = synchronized(lock) { totalPausedUs }

    fun start(nowMonotonicUs: Long) {
        synchronized(lock) {
            sessionStartUs = nowMonotonicUs
            baseTimeUs = -1L
            pauseStartUs = -1L
            totalPausedUs = 0L
            lastResumeUs = nowMonotonicUs
            awaitingVideoKeyframe = true
            videoClockSkewUs = Long.MIN_VALUE
            lastVideoPtsUs = -1L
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
        pauseStartUs = -1L
        lastResumeUs = nowMonotonicUs
        awaitingVideoKeyframe = true
        audioExpectedNextPtsUs = -1L
        true
    }

    fun elapsedActiveUs(nowMonotonicUs: Long): Long = synchronized(lock) {
        val origin = when {
            baseTimeUs >= 0L -> baseTimeUs
            sessionStartUs >= 0L -> sessionStartUs
            else -> return 0L
        }
        val effectiveNow = if (pauseStartUs >= 0L) pauseStartUs else nowMonotonicUs
        (effectiveNow - origin - totalPausedUs).coerceAtLeast(0L)
    }

    /**
     * Maps a video encoder output buffer timestamp into the unified active timeline.
     * Returns [DROP_PTS] while paused, for pre-resume stale buffers, or while waiting for a post-resume I-frame.
     */
    fun mapVideoPts(rawCodecPtsUs: Long, nowMonotonicUs: Long, isKeyFrame: Boolean): Long = synchronized(lock) {
        if (pauseStartUs >= 0L) return DROP_PTS

        if (videoClockSkewUs == Long.MIN_VALUE) {
            val diff = rawCodecPtsUs - nowMonotonicUs
            videoClockSkewUs = if (abs(diff) > CLOCK_SKEW_THRESHOLD_US) diff else 0L
        }
        val monotonicUs = rawCodecPtsUs - videoClockSkewUs
        if (monotonicUs < lastResumeUs) return DROP_PTS

        if (awaitingVideoKeyframe) {
            if (!isKeyFrame) return DROP_PTS
            awaitingVideoKeyframe = false
        }

        if (baseTimeUs < 0L) baseTimeUs = monotonicUs
        val rawActivePts = (monotonicUs - baseTimeUs - totalPausedUs).coerceAtLeast(0L)
        val strictlyIncreasingPts = if (lastVideoPtsUs < 0L) {
            rawActivePts
        } else {
            maxOf(rawActivePts, lastVideoPtsUs + 1L)
        }
        lastVideoPtsUs = strictlyIncreasingPts
        strictlyIncreasingPts
    }

    /**
     * Maps a captured PCM audio chunk into the unified active timeline.
     * Maintains sample-accurate pacing within contiguous runs while re-anchoring when clock drift exceeds threshold.
     */
    fun mapAudioPts(captureEndMonotonicUs: Long, frames: Int, sampleRate: Int): Long = synchronized(lock) {
        if (pauseStartUs >= 0L || frames <= 0 || sampleRate <= 0) return DROP_PTS
        val chunkDurationUs = frames * 1_000_000L / sampleRate
        val captureStartUs = captureEndMonotonicUs - chunkDurationUs
        if (captureStartUs < lastResumeUs) return DROP_PTS

        if (baseTimeUs < 0L) baseTimeUs = captureStartUs
        val clockPtsUs = (captureStartUs - baseTimeUs - totalPausedUs).coerceAtLeast(0L)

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

    /** Guards encoded audio output buffers against late post-pause emissions or non-monotonic codec timestamps. */
    fun filterEncodedAudioOutputPts(encodedPtsUs: Long): Long = synchronized(lock) {
        if (encodedPtsUs < 0L) return DROP_PTS
        encodedPtsUs
    }
}
