package com.nessuno6.collectioncapture

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.animation.PathInterpolator
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

class CollectionCaptureService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var lastForegroundPackage: String = ""

    @Volatile
    private var isCapturing: Boolean = false

    private var volUpPressed: Boolean = false
    private var powerPressed: Boolean = false
    private var volUpDownAtMs: Long = 0L
    private var powerDownAtMs: Long = 0L
    private var lastVoiceTriggerAtMs: Long = 0L
    private var suppressNextVolUpRelease: Boolean = false

    private var voiceOverlay: BixbyVoiceOverlayController? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        voiceOverlay = BixbyVoiceOverlayController(this)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!isVoiceComboEnabled(this)) return super.onKeyEvent(event)
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_POWER) {
            return super.onKeyEvent(event)
        }
        val now = SystemClock.uptimeMillis()
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount > 0) return suppressNextVolUpRelease
                if (code == KeyEvent.KEYCODE_VOLUME_UP) {
                    volUpPressed = true
                    volUpDownAtMs = now
                    if (powerPressed && (now - powerDownAtMs) <= CHORD_WINDOW_MS &&
                        (now - lastVoiceTriggerAtMs) > COMBO_COOLDOWN_MS
                    ) {
                        lastVoiceTriggerAtMs = now
                        suppressNextVolUpRelease = true
                        mainHandler.post { triggerVoiceCapture() }
                        return true
                    }
                } else {
                    powerPressed = true
                    powerDownAtMs = now
                    if (volUpPressed && (now - volUpDownAtMs) <= CHORD_WINDOW_MS &&
                        (now - lastVoiceTriggerAtMs) > COMBO_COOLDOWN_MS
                    ) {
                        lastVoiceTriggerAtMs = now
                        suppressNextVolUpRelease = true
                        mainHandler.post { triggerVoiceCapture() }
                        return true
                    }
                }
            }
            KeyEvent.ACTION_UP -> {
                if (code == KeyEvent.KEYCODE_VOLUME_UP) {
                    volUpPressed = false
                    if (suppressNextVolUpRelease) {
                        suppressNextVolUpRelease = false
                        return true
                    }
                } else {
                    powerPressed = false
                }
            }
        }
        return super.onKeyEvent(event)
    }

    fun triggerVoiceCapture() {
        mainHandler.post {
            triggerHaptic()
            // Prefer launching My Collection's translucent VoiceCaptureOverlayActivity first:
            // AccessibilityService has BAL exemption (mIsAllowedBgActivityStartsByBinding=true),
            // and a real TOP translucent Activity gets full Android 11–17 While-In-Use microphone
            // access (avoiding background AccessibilityService mic silencing) and prompts for
            // RECORD_AUDIO on the spot if needed.
            if (!VoiceNoteShortcutService.launchVoiceOverlay(this)) {
                voiceOverlay?.showAndListen()
            }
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
                lastForegroundPackage = pkg
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        voiceOverlay?.dismissOverlay()
        voiceOverlay = null
        if (activeInstance === this) activeInstance = null
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    fun triggerDelayedCapture(delayMs: Long = 160L) {
        if (isCapturing) return
        isCapturing = true
        mainHandler.postDelayed({ captureNow() }, delayMs)
    }

    private fun captureNow() {
        val foregroundPkg = lastForegroundPackage.ifBlank {
            rootInActiveWindow?.packageName?.toString().orEmpty()
                .takeIf { it != packageName }
                .orEmpty()
        }
        val pageContext = runCatching {
            ActiveUrlExtractor.extract(this, foregroundPkg)
        }.getOrDefault(ExtractedPageContext())

        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val hardwareBuffer = screenshot.hardwareBuffer
                    val colorSpace = screenshot.colorSpace
                    val hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                    if (hwBitmap == null) {
                        hardwareBuffer.close()
                        isCapturing = false
                        return
                    }
                    val softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                    hwBitmap.recycle()
                    hardwareBuffer.close()

                    // Play One UI 9.5 vibrant capture edge-glow + subtle haptic right after capture
                    triggerHaptic()
                    showCaptureEdgeRipple()

                    ioExecutor.execute {
                        try {
                            val dir = File(cacheDir, "captures").apply { mkdirs() }
                            pruneOldCaptures(dir)
                            val outFile = File(dir, "cap_${System.currentTimeMillis()}.png")
                            FileOutputStream(outFile).use { fos ->
                                softBitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
                            }
                            softBitmap.recycle()

                            sendToMyCollection(outFile, foregroundPkg, pageContext)
                        } catch (t: Throwable) {
                            mainHandler.post {
                                Toast.makeText(
                                    applicationContext,
                                    "Capture failed",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        } finally {
                            isCapturing = false
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    isCapturing = false
                    Toast.makeText(
                        applicationContext,
                        "Unable to capture screen",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            },
        )
    }

    private fun sendToMyCollection(pngFile: File, sourcePkg: String, pageContext: ExtractedPageContext) {
        val isTargetInstalled = runCatching {
            packageManager.getPackageInfo(MY_COLLECTION_PACKAGE, 0)
            true
        }.getOrDefault(false)

        if (!isTargetInstalled) {
            mainHandler.post {
                Toast.makeText(applicationContext, "Install My Collection first", Toast.LENGTH_SHORT).show()
            }
            return
        }

        val uri = FileProvider.getUriForFile(
            this,
            "${packageName}.fileprovider",
            pngFile,
        )
        grantUriPermission(MY_COLLECTION_PACKAGE, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)

        val sourceAppName = if (sourcePkg.isNotBlank()) {
            runCatching {
                val ai = packageManager.getApplicationInfo(sourcePkg, 0)
                packageManager.getApplicationLabel(ai).toString()
            }.getOrDefault("")
        } else {
            ""
        }

        val intent = Intent(ACTION_CAPTURE_AND_ANALYZE).apply {
            setPackage(MY_COLLECTION_PACKAGE)
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(EXTRA_SOURCE_PACKAGE, sourcePkg)
            putExtra(EXTRA_SOURCE_APP, sourceAppName)
            if (pageContext.url.isNotBlank()) putExtra(EXTRA_SOURCE_URL, pageContext.url)
            if (pageContext.mediaTitle.isNotBlank()) putExtra(EXTRA_MEDIA_TITLE, pageContext.mediaTitle)
            if (pageContext.mediaChannel.isNotBlank()) putExtra(EXTRA_MEDIA_CHANNEL, pageContext.mediaChannel)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        sendBroadcast(intent)
    }

    private fun pruneOldCaptures(dir: File) {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
        files.drop(5).forEach { runCatching { it.delete() } }
    }

    private fun triggerHaptic() {
        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vib.vibrate(VibrationEffect.createOneShot(22L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun showCaptureEdgeRipple() {
        runCatching {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val rippleView = EdgeRippleView(this)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            wm.addView(rippleView, params)
            rippleView.start {
                runCatching { wm.removeView(rippleView) }
            }
        }
    }

    private class EdgeRippleView(context: Context) : View(context) {
        private var progress = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val rect = RectF()

        fun start(onEnd: () -> Unit) {
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 720L
                interpolator = PathInterpolator(0.22f, 0.25f, 0f, 1f)
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) = onEnd()
                    },
                )
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val density = resources.displayMetrics.density
            val alpha = ((1f - progress) * 235f).toInt().coerceIn(0, 255)
            val stroke = (18f * density * (1f - progress * 0.65f)).coerceAtLeast(2f * density)
            val inset = stroke / 2f
            val corner = 32f * density

            paint.strokeWidth = stroke
            paint.shader = LinearGradient(
                0f,
                h * progress,
                w,
                h * (1f - progress),
                intArrayOf(
                    0xFF2FD3A8.toInt(), // ONEUI-OK: Galaxy AI gradient
                    0xFF2CC4DE.toInt(), // ONEUI-OK: Galaxy AI gradient
                    0xFF387AFF.toInt(), // ONEUI-OK: Galaxy AI gradient
                    0xFF6462F6.toInt(), // ONEUI-OK: Galaxy AI gradient
                ),
                floatArrayOf(0f, 0.35f, 0.7f, 1f),
                Shader.TileMode.CLAMP,
            )
            paint.alpha = alpha
            rect.set(inset, inset, w - inset, h - inset)
            canvas.drawRoundRect(rect, corner, corner, paint)
        }
    }

    companion object {
        const val MY_COLLECTION_PACKAGE = "com.nessuno6.mycollection"
        const val ACTION_CAPTURE_AND_ANALYZE = "com.nessuno6.mycollection.ACTION_CAPTURE_AND_ANALYZE"
        const val ACTION_SAVE_VOICE_NOTE = "com.nessuno6.mycollection.ACTION_SAVE_VOICE_NOTE"
        const val ACTION_SAVE_VOICE_AUDIO = "com.nessuno6.mycollection.ACTION_SAVE_VOICE_AUDIO"
        const val ACTION_VOICE_OVERLAY = "com.nessuno6.mycollection.ACTION_VOICE_OVERLAY"
        const val EXTRA_TOGGLE_SAVE = "extra_toggle_save"
        const val EXTRA_TRANSCRIPT = "extra_transcript"
        const val EXTRA_DURATION_MS = "extra_duration_ms"
        const val EXTRA_SOURCE_PACKAGE = "extra_source_package"
        const val EXTRA_SOURCE_APP = "extra_source_app"
        const val EXTRA_SOURCE_URL = "extra_source_url"
        const val EXTRA_MEDIA_TITLE = "extra_media_title"
        const val EXTRA_MEDIA_CHANNEL = "extra_media_channel"

        private const val PREFS_NAME = "collection_capture_prefs"
        private const val KEY_VOICE_COMBO_ENABLED = "voice_combo_enabled"
        private const val CHORD_WINDOW_MS = 350L
        private const val COMBO_COOLDOWN_MS = 1200L

        @Volatile
        private var activeInstance: CollectionCaptureService? = null

        fun isRunning(): Boolean = activeInstance != null

        fun activeServiceContext(): Context? = activeInstance

        fun currentForegroundPackage(): String = activeInstance?.lastForegroundPackage.orEmpty()

        fun isVoiceComboEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_VOICE_COMBO_ENABLED, true)

        fun setVoiceComboEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_VOICE_COMBO_ENABLED, enabled)
                .apply()
        }

        fun requestCapture(delayMs: Long = 160L): Boolean {
            val svc = activeInstance ?: return false
            svc.triggerDelayedCapture(delayMs)
            return true
        }

        fun showNativeVoiceOverlay(): Boolean {
            val svc = activeInstance ?: return false
            svc.triggerVoiceCapture()
            return true
        }

        fun requestVoiceCapture(context: Context): Boolean {
            val svc = activeInstance
            if (svc != null) {
                svc.triggerVoiceCapture()
                return true
            }
            if (VoiceNoteShortcutService.launchVoiceOverlay(context)) {
                return true
            }
            return VoiceNoteShortcutService.showNativeVoiceOverlay()
        }
    }
}
