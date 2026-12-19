package com.shilapi.diplay.lite

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper

class VideoRehangPlaceholderActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val finishTask = Runnable {
        if (!isFinishing) {
            LiteLog.log("ui", "surface placeholder: finish")
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        LiteLog.log("ui", "surface placeholder: created")
    }

    override fun onResume() {
        super.onResume()
        LiteLog.log("ui", "surface placeholder: shown")
        handler.removeCallbacks(finishTask)
        handler.postDelayed(finishTask, FINISH_DELAY_MS)
    }

    override fun onPause() {
        handler.removeCallbacks(finishTask)
        super.onPause()
    }

    companion object {
        const val FINISH_DELAY_MS = 250L
    }
}
