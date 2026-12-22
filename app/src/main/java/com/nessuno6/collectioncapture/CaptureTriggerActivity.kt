package com.nessuno6.collectioncapture

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle

/**
 * Invisible launcher activity targeted by Samsung Home Up gestures/shortcuts.
 * When the Accessibility Service is active, it immediately finishes (0ms flash) and triggers
 * a clean background screen capture + Gemini analysis in My Collection.
 */
class CaptureTriggerActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (CollectionCaptureService.isRunning()) {
            CollectionCaptureService.requestCapture()
        } else {
            startActivity(
                Intent(this, SetupActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                },
            )
        }
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
