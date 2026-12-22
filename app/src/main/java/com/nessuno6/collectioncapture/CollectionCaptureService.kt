package com.nessuno6.collectioncapture

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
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
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Display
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

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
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

                            sendToMyCollection(outFile, foregroundPkg)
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

    private fun sendToMyCollection(pngFile: File, sourcePkg: String) {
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
                    0xFF7C4DFF.toInt(), // ONEUI-OK: brand gradient
                    0xFFFF4D8D.toInt(), // ONEUI-OK: brand gradient
                    0xFFFF8A3D.toInt(), // ONEUI-OK: brand gradient
                ),
                floatArrayOf(0f, 0.52f, 1f),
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
        const val EXTRA_SOURCE_PACKAGE = "extra_source_package"
        const val EXTRA_SOURCE_APP = "extra_source_app"

        @Volatile
        private var activeInstance: CollectionCaptureService? = null

        fun isRunning(): Boolean = activeInstance != null

        fun requestCapture(delayMs: Long = 160L): Boolean {
            val svc = activeInstance ?: return false
            svc.triggerDelayedCapture(delayMs)
            return true
        }
    }
}
