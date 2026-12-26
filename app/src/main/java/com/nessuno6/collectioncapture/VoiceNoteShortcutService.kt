package com.nessuno6.collectioncapture

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast

/**
 * Accessibility Shortcut target for Samsung's native
 * Settings -> Accessibility -> Installed apps -> My Collection voice note ->
 * My Collection voice note shortcut -> Press Side and Volume up buttons.
 *
 * Uses CollectionCaptureService's TYPE_ACCESSIBILITY_OVERLAY Bixby voice recorder directly
 * (no Background Activity Launch block, no SYSTEM_ALERT_WINDOW needed), with fallback to
 * its own TYPE_ACCESSIBILITY_OVERLAY or My Collection's VoiceCaptureOverlayActivity.
 */
class VoiceNoteShortcutService : AccessibilityService() {

    private var buttonCallback: AccessibilityButtonController.AccessibilityButtonCallback? = null
    private var fallbackOverlay: BixbyVoiceOverlayController? = null

    @Volatile
    private var lastForegroundPkg: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        fallbackOverlay = BixbyVoiceOverlayController(this)

        val currentPkg = resolveCurrentForegroundPackage()
        if (currentPkg.isNotBlank()) lastForegroundPkg = currentPkg

        val controller = accessibilityButtonController
        val cb = object : AccessibilityButtonController.AccessibilityButtonCallback() {
            override fun onClicked(controller: AccessibilityButtonController) {
                Log.i(TAG, "AccessibilityButtonCallback.onClicked fired")
                if (CollectionCaptureService.isVoiceComboEnabled(this@VoiceNoteShortcutService)) {
                    triggerFromShortcut()
                }
            }
        }
        buttonCallback = cb
        runCatching { controller.registerAccessibilityButtonCallback(cb) }

        if (CollectionCaptureService.isVoiceComboEnabled(this) && !isSettingsPackage(currentPkg)) {
            triggerFromShortcut()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString().orEmpty()
            if (pkg.isNotBlank() &&
                pkg != packageName &&
                pkg != "com.android.systemui" &&
                !pkg.contains("inputmethod", ignoreCase = true)
            ) {
                lastForegroundPkg = pkg
            }
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        val currentPkg = resolveCurrentForegroundPackage().ifBlank { lastForegroundPkg }
        buttonCallback?.let { cb ->
            runCatching { accessibilityButtonController.unregisterAccessibilityButtonCallback(cb) }
        }
        buttonCallback = null
        fallbackOverlay?.dismissOverlay()
        fallbackOverlay = null
        if (activeInstance === this) activeInstance = null

        // If toggled OFF via Side + Volume up outside Settings, also open the overlay via
        // CollectionCaptureService so every single Side + Volume up press works!
        if (CollectionCaptureService.isVoiceComboEnabled(this) && !isSettingsPackage(currentPkg)) {
            triggerFromUnbind()
        }
        return super.onUnbind(intent)
    }

    override fun onInterrupt() = Unit

    private fun triggerFromShortcut() {
        val now = SystemClock.uptimeMillis()
        if (now - lastLaunchUptimeMs < TRIGGER_DEBOUNCE_MS) return
        lastLaunchUptimeMs = now

        // Prefer CollectionCaptureService's TYPE_ACCESSIBILITY_OVERLAY (stays alive across shortcut toggles)
        if (CollectionCaptureService.showNativeVoiceOverlay()) return
        // Else show directly on this service's own TYPE_ACCESSIBILITY_OVERLAY
        if (fallbackOverlay?.showAndListen() == true) return
        // Else fall back to launching My Collection's VoiceCaptureOverlayActivity
        launchVoiceOverlay(this)
    }

    private fun triggerFromUnbind() {
        val now = SystemClock.uptimeMillis()
        if (now - lastLaunchUptimeMs < TRIGGER_DEBOUNCE_MS) return
        lastLaunchUptimeMs = now

        if (CollectionCaptureService.showNativeVoiceOverlay()) return
        val ctx: Context = CollectionCaptureService.activeServiceContext() ?: this
        launchVoiceOverlay(ctx)
    }

    private fun resolveCurrentForegroundPackage(): String {
        val fromCapture = CollectionCaptureService.currentForegroundPackage()
        if (fromCapture.isNotBlank()) return fromCapture
        return runCatching { rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault("")
    }

    companion object {
        private const val TAG = "VoiceNoteShortcut"
        private const val TRIGGER_DEBOUNCE_MS = 1200L

        @Volatile
        private var activeInstance: VoiceNoteShortcutService? = null

        @Volatile
        private var lastLaunchUptimeMs: Long = 0L

        fun isRunning(): Boolean = activeInstance != null

        fun showNativeVoiceOverlay(): Boolean {
            val svc = activeInstance ?: return false
            return svc.fallbackOverlay?.showAndListen() == true
        }

        private fun isSettingsPackage(pkg: String): Boolean {
            if (pkg.isBlank()) return false
            return pkg == "com.android.settings" ||
                pkg == "com.samsung.accessibility" ||
                pkg.startsWith("com.samsung.android.accessibility")
        }

        fun launchVoiceOverlay(context: Context) {
            val installed = runCatching {
                context.packageManager.getPackageInfo(CollectionCaptureService.MY_COLLECTION_PACKAGE, 0)
                true
            }.getOrDefault(false)

            if (!installed) {
                Toast.makeText(context.applicationContext, "Install My Collection first", Toast.LENGTH_SHORT).show()
                return
            }

            runCatching {
                val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                }
                vib.vibrate(VibrationEffect.createOneShot(22L, VibrationEffect.DEFAULT_AMPLITUDE))
            }

            val intent = Intent(CollectionCaptureService.ACTION_VOICE_OVERLAY).apply {
                component = ComponentName(
                    CollectionCaptureService.MY_COLLECTION_PACKAGE,
                    "${CollectionCaptureService.MY_COLLECTION_PACKAGE}.capture.VoiceCaptureOverlayActivity",
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }

            val launched = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val opts = ActivityOptions.makeBasic()
                        .setPendingIntentBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                        )
                        .toBundle()
                    val pi = PendingIntent.getActivity(
                        context,
                        4102,
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        opts,
                    )
                    pi.send(context, 0, null, null, null, null, opts)
                } else {
                    context.startActivity(intent)
                }
                true
            }.getOrDefault(false)

            if (!launched) {
                runCatching { context.startActivity(intent) }.onFailure {
                    Toast.makeText(context.applicationContext, "Unable to start voice capture", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
