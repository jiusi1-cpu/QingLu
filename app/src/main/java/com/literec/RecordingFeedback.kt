package com.literec

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

internal object RecordingFeedback {
    fun started(context: Context) {
        vibrate(context, longArrayOf(0L, 24L))
    }

    fun saved(context: Context) {
        vibrate(context, longArrayOf(0L, 23L, 60L, 23L))
    }

    @Suppress("DEPRECATION")
    private fun vibrate(context: Context, timing: LongArray) {
        try {
            val motor = if (Build.VERSION.SDK_INT >= 31)
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            else context.getSystemService(Vibrator::class.java)
            if (motor == null || !motor.hasVibrator()) return
            if (Build.VERSION.SDK_INT < 26) {
                motor.vibrate(timing, -1)
                return
            }
            val effect = VibrationEffect.createWaveform(timing, -1)
            if (Build.VERSION.SDK_INT >= 33) {
                motor.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION))
            } else {
                val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build()
                motor.vibrate(effect, attributes)
            }
        } catch (_: RuntimeException) {
            // Vibration is optional on devices without a usable motor.
        }
    }
}
