package com.literec

import java.util.Locale

internal object Highlights {
    fun overlayClock(ms: Long): String {
        val s = ms.coerceAtLeast(0L) / 1000L
        val hours = s / 3600L
        return if (hours == 0L) String.format(Locale.ROOT, "%02d:%02d", s / 60L, s % 60L)
        else String.format(Locale.ROOT, "%d:%02d:%02d", hours, s / 60L % 60L, s % 60L)
    }

    fun clock(ms: Long): String {
        val s = ms.coerceAtLeast(0L) / 1000L
        return String.format(Locale.ROOT, "%02d:%02d:%02d", s / 3600L, s / 60L % 60L, s % 60L)
    }

    fun timecode(us: Long): String {
        val ms = us.coerceAtLeast(0L) / 1000L
        val time = clock(ms)
        val fraction = String.format(Locale.ROOT, "%03d", ms % 1000L)
        return if (ms < 3_600_000L) "${time.substring(3)}.$fraction" else "$time.$fraction"
    }
}
