package com.literec

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout

/** Owns the system consent while the previously visible game stays behind the translucent window. */
class ProjectionTrampolineActivity : Activity() {
    companion object {
        private const val LAST_SOURCES = "last_sources"
        private const val SKIP_COUNTDOWN = "skip_countdown"
        private const val HANDOFF = "handoff"

        fun intent(context: Context, useLastSources: Boolean = false, skipCountdown: Boolean = true): Intent =
            Intent(context, ProjectionTrampolineActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .apply { if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                .putExtra(LAST_SOURCES, useLastSources)
                .putExtra(SKIP_COUNTDOWN, skipCountdown)
    }

    private lateinit var flow: StartFlow
    private var handoff = false
    private val main = Handler(Looper.getMainLooper())
    private val serviceAccepted = Runnable { if (handoff && !flow.waitingForRecorder()) finish() }
    private val handoffTimeout = Runnable { if (handoff) flow.expireHandoff() }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
        setContentView(FrameLayout(this))
        val prefs = Prefs(this)
        handoff = savedInstanceState?.getBoolean(HANDOFF) == true
        RecState.listeners.add(serviceAccepted)
        flow = StartFlow(this, prefs, savedInstanceState, intent.getBooleanExtra(SKIP_COUNTDOWN, true)) { accepted ->
            if (accepted) {
                // Keep the activity visible until the foreground service promotes itself.
                handoff = true
                main.postDelayed(handoffTimeout, 8_000L)
                serviceAccepted.run()
            } else finish()
        }
        if (savedInstanceState == null) {
            val last = intent.getBooleanExtra(LAST_SOURCES, false)
            flow.begin(screen = !last || prefs.screen, sys = !last || prefs.sys, mic = prefs.mic)
        } else if (handoff) {
            main.postDelayed(handoffTimeout, 8_000L)
            serviceAccepted.run()
        }
        else flow.restoreUi(savedInstanceState)
    }

    override fun onPostResume() {
        super.onPostResume()
        flow.setResumed(true)
    }

    override fun onPause() {
        flow.setResumed(false)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::flow.isInitialized) flow.onFocusGained()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        flow.saveState(outState)
        outState.putBoolean(HANDOFF, handoff)
    }

    override fun onDestroy() {
        RecState.listeners.remove(serviceAccepted)
        main.removeCallbacks(handoffTimeout)
        if (::flow.isInitialized) flow.dispose(isChangingConfigurations)
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (!flow.onActivityResult(requestCode, resultCode, data)) {
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (!flow.onPermissionsResult(requestCode)) {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        }
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        overridePendingTransition(0, 0)
    }
}
