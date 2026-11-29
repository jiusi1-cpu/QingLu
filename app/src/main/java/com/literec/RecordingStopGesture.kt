package com.literec

/** Two deliberate taps are required. Drags and recording state changes clear the window. */
internal class RecordingStopGesture {
    companion object {
        const val WAKE_MS = 3000L
    }

    private var armedUntil = Long.MIN_VALUE

    fun isArmed(now: Long): Boolean = now < armedUntil

    fun tap(now: Long): Boolean {
        val wasArmed = isArmed(now)
        armedUntil = if (wasArmed) Long.MIN_VALUE else now + WAKE_MS
        return wasArmed
    }

    fun disarm() { armedUntil = Long.MIN_VALUE }
}
