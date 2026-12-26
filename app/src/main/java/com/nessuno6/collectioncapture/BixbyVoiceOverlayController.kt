package com.nessuno6.collectioncapture

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import kotlin.math.sin

/**
 * Displays a Bixby-style floating bottom voice recorder pill directly as a
 * TYPE_ACCESSIBILITY_OVERLAY window (zero Background Activity Launch restrictions,
 * zero SYSTEM_ALERT_WINDOW required, zero app switching).
 *
 * - Records lightweight 16 kHz mono AAC (.m4a) audio in ANY language (Italian / English / mixed)
 * - Live 4-bar blue Bixby waveform + bottom aurora driven directly by MediaRecorder amplitude
 * - When you finish speaking (tap ✓, tap the waveform, or press Side + Vol up again), sends the
 *   .m4a file to My Collection via ACTION_SAVE_VOICE_AUDIO so System Intelligence transcribes it
 *   on-device with Whisper Base INT8 (IT/EN) and offloads analysis to your paired device.
 */
class BixbyVoiceOverlayController(private val service: AccessibilityService) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootOverlay: FrameLayout? = null
    private var pillContainer: LinearLayout? = null
    private var auroraView: BottomAuroraView? = null
    private var statusText: TextView? = null
    private var equalizerView: BixbyEqualizerView? = null

    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var recordingStartedAtMs: Long = 0L
    private var isShowing: Boolean = false
    private var hasFinished: Boolean = false

    private val isItalian: Boolean
        get() = Locale.getDefault().language.equals("it", ignoreCase = true)

    private val ampTicker = object : Runnable {
        override fun run() {
            if (!isShowing || hasFinished) return
            val rec = recorder ?: return
            val amp = runCatching { rec.maxAmplitude }.getOrDefault(0)
            // Normalize MediaRecorder.maxAmplitude (0..32767) smoothly into 0.20..1.0
            val norm = (amp / 14000f).coerceIn(0.20f, 1f)
            equalizerView?.setLevel(norm)
            auroraView?.setLevel(norm)

            val elapsedSec = ((SystemClock.elapsedRealtime() - recordingStartedAtMs) / 1000L).coerceAtLeast(0L)
            val mm = elapsedSec / 60L
            val ss = elapsedSec % 60L
            val timer = String.format(Locale.US, "%02d:%02d", mm, ss)
            val prefix = if (isItalian) "Registrazione" else "Recording"
            statusText?.text = "$prefix · $timer"

            mainHandler.postDelayed(this, 70L)
        }
    }

    fun isActive(): Boolean = isShowing

    fun showAndListen(): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { showAndListenInternal() }
            return true
        }
        return showAndListenInternal()
    }

    private fun showAndListenInternal(): Boolean {
        if (isShowing) {
            finishAndSave()
            return true
        }

        val hasMic = ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        hasFinished = false
        isShowing = true

        val isDark = (service.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val density = service.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density).toInt()

        val root = FrameLayout(service).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { cancelAndDismiss() }
        }

        // 1. Full-screen Bixby dim scrim + soft U-shaped ambient bottom/edge aurora (zero cutoff)
        val aurora = BottomAuroraView(service, isDark).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            alpha = 0f
        }
        root.addView(aurora)
        auroraView = aurora

        // 2. Floating white/frosted rounded capsule pill
        val pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(32f).toFloat()
            setColor(if (isDark) 0xF21C2029.toInt() else 0xF7FCFDFF.toInt()) // ONEUI-OK: frosted voice pill
        }
        val pill = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = pillBg
            elevation = dp(14f).toFloat()
            setPadding(dp(16f), dp(7f), dp(14f), dp(12f))
            isClickable = true
            isFocusable = false
            alpha = 0f
            translationY = dp(42f).toFloat()
        }

        // Subtle centered top grab-handle bar (matching Bixby screenshot)
        val handle = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(2f).toFloat()
                setColor(if (isDark) 0xFF3E4452.toInt() else 0xFFD0D4DC.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(dp(28f), dp(3f)).apply {
                bottomMargin = dp(7f)
            }
        }
        pill.addView(handle)

        val contentRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        // Left: My Collection 3D blue-gradient Memory Cube icon
        val iconView = ImageView(service).apply {
            setImageResource(R.drawable.ic_launcher_mc_badge)
            layoutParams = LinearLayout.LayoutParams(dp(32f), dp(32f)).apply {
                marginEnd = dp(12f)
            }
        }
        contentRow.addView(iconView)

        // Center: Recording timer (or microphone permission prompt)
        val textPrimary = if (isDark) 0xFFFAFAFC.toInt() else 0xFF0A0A0D.toInt()
        val textSecondary = if (isDark) 0xFF9EA2AC.toInt() else 0xFF686B74.toInt()
        val tv = TextView(service).apply {
            text = when {
                !hasMic -> if (isItalian) "Consenti microfono in Save to Collection" else "Allow microphone in Save to Collection"
                isItalian -> "Registrazione · 00:00"
                else -> "Recording · 00:00"
            }
            setTextColor(if (!hasMic) 0xFF387AFF.toInt() else textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
            if (!hasMic) {
                setOnClickListener {
                    cancelAndDismiss()
                    runCatching {
                        service.startActivity(
                            Intent(service, SetupActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            },
                        )
                    }
                }
            }
        }
        contentRow.addView(tv)
        statusText = tv

        // Cancel button (×)
        val cancelBtn = TextView(service).apply {
            text = "✕"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f)).apply {
                marginEnd = dp(2f)
            }
            setOnClickListener { cancelAndDismiss() }
        }
        contentRow.addView(cancelBtn)

        // Done / Stop & Save button (✓)
        if (hasMic) {
            val doneBtn = TextView(service).apply {
                text = "✓"
                setTextColor(0xFF387AFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f)).apply {
                    marginEnd = dp(4f)
                }
                setOnClickListener { finishAndSave() }
            }
            contentRow.addView(doneBtn)
        }

        // Right: 4 animated blue Bixby equalizer bars (tap to finish & save)
        val eq = BixbyEqualizerView(service).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38f), dp(32f))
            setOnClickListener {
                if (hasMic) finishAndSave() else cancelAndDismiss()
            }
        }
        contentRow.addView(eq)
        equalizerView = eq

        pill.addView(contentRow)

        val navBarHeight = resolveNavBarHeight()
        val pillParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply {
            marginStart = dp(20f)
            marginEnd = dp(20f)
            bottomMargin = navBarHeight + dp(18f)
        }
        root.addView(pill, pillParams)
        pillContainer = pill
        rootOverlay = root

        val windowParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val attached = runCatching {
            wm.addView(root, windowParams)
            true
        }.onFailure { err ->
            Log.e(TAG, "Failed to attach TYPE_ACCESSIBILITY_OVERLAY", err)
        }.getOrDefault(false)

        if (!attached) {
            isShowing = false
            cleanupViews()
            return false
        }

        // Smooth One UI slide-up + fade-in
        aurora.animate().alpha(1f).setDuration(240L).start()
        pill.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(280L)
            .setInterpolator(DecelerateInterpolator(2f))
            .start()

        aurora.start()
        eq.start()

        if (hasMic) {
            if (!startAudioRecording()) {
                Toast.makeText(
                    service.applicationContext,
                    if (isItalian) "Impossibile avviare il microfono" else "Unable to start microphone",
                    Toast.LENGTH_SHORT,
                ).show()
                dismissOverlay()
                return false
            }
        } else {
            mainHandler.postDelayed({ if (isShowing && !hasFinished) cancelAndDismiss() }, 4200L)
        }
        return true
    }

    private fun startAudioRecording(): Boolean {
        stopAndReleaseRecorder(deleteFile = true)
        return runCatching {
            val dir = File(service.cacheDir, "captures").apply { mkdirs() }
            val out = File(dir, "voice_${System.currentTimeMillis()}.m4a")
            val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(service)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioChannels(1)
            mr.setAudioSamplingRate(16_000)
            mr.setAudioEncodingBitRate(64_000)
            mr.setOutputFile(out.absolutePath)
            mr.prepare()
            mr.start()

            recorder = mr
            outputFile = out
            recordingStartedAtMs = SystemClock.elapsedRealtime()
            mainHandler.post(ampTicker)
            true
        }.onFailure { err ->
            Log.e(TAG, "MediaRecorder start failed", err)
            stopAndReleaseRecorder(deleteFile = true)
        }.getOrDefault(false)
    }

    fun finishAndSave() {
        if (hasFinished) return
        hasFinished = true
        mainHandler.removeCallbacks(ampTicker)

        val elapsedMs = (SystemClock.elapsedRealtime() - recordingStartedAtMs).coerceAtLeast(0L)
        val file = outputFile
        val rec = recorder
        recorder = null
        outputFile = null

        val stoppedOk = runCatching {
            rec?.stop()
            rec?.release()
            true
        }.onFailure { err ->
            Log.w(TAG, "MediaRecorder stop failed (clip may be too short)", err)
            runCatching { rec?.release() }
        }.getOrDefault(false)

        if (stoppedOk && file != null && file.exists() && file.length() > 1024L && elapsedMs >= 350L) {
            sendAudioToMyCollection(file, elapsedMs)
        } else {
            runCatching { file?.delete() }
            Toast.makeText(
                service.applicationContext,
                if (isItalian) "Registrazione troppo breve" else "Recording too short",
                Toast.LENGTH_SHORT,
            ).show()
        }
        dismissOverlay()
    }

    fun cancelAndDismiss() {
        if (hasFinished) return
        hasFinished = true
        mainHandler.removeCallbacks(ampTicker)
        stopAndReleaseRecorder(deleteFile = true)
        dismissOverlay()
    }

    private fun sendAudioToMyCollection(audioFile: File, durationMs: Long) {
        val installed = runCatching {
            service.packageManager.getPackageInfo(CollectionCaptureService.MY_COLLECTION_PACKAGE, 0)
            true
        }.getOrDefault(false)

        if (!installed) {
            Toast.makeText(service.applicationContext, "Install My Collection first", Toast.LENGTH_SHORT).show()
            return
        }

        runCatching {
            val uri = FileProvider.getUriForFile(
                service,
                "${service.packageName}.fileprovider",
                audioFile,
            )
            service.grantUriPermission(
                CollectionCaptureService.MY_COLLECTION_PACKAGE,
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
            val intent = Intent(CollectionCaptureService.ACTION_SAVE_VOICE_AUDIO).apply {
                setPackage(CollectionCaptureService.MY_COLLECTION_PACKAGE)
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(CollectionCaptureService.EXTRA_DURATION_MS, durationMs)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            service.sendBroadcast(intent)
        }.onFailure { err ->
            Log.e(TAG, "Failed to send voice audio to My Collection", err)
            Toast.makeText(service.applicationContext, "Unable to save voice note", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopAndReleaseRecorder(deleteFile: Boolean) {
        val rec = recorder
        recorder = null
        if (rec != null) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        if (deleteFile) {
            runCatching { outputFile?.delete() }
            outputFile = null
        }
    }

    fun dismissOverlay() {
        mainHandler.removeCallbacksAndMessages(null)
        stopAndReleaseRecorder(deleteFile = false)
        val overlay = rootOverlay ?: run {
            isShowing = false
            return
        }
        isShowing = false
        auroraView?.stop()
        equalizerView?.stop()

        val pill = pillContainer
        if (pill != null) {
            overlay.animate().alpha(0f).setDuration(150L).withEndAction {
                runCatching { wm.removeView(overlay) }
                cleanupViews()
            }.start()
        } else {
            runCatching { wm.removeView(overlay) }
            cleanupViews()
        }
    }

    private fun cleanupViews() {
        rootOverlay = null
        pillContainer = null
        auroraView = null
        statusText = null
        equalizerView = null
    }

    private fun resolveNavBarHeight(): Int {
        val id = service.resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) service.resources.getDimensionPixelSize(id) else (24 * service.resources.displayMetrics.density).toInt()
    }

    private class BottomAuroraView(context: Context, private val isDark: Boolean) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val scrimPaint = Paint().apply {
            color = if (isDark) 0x52000000 else 0x2810141E
        }
        private var pulse = 1f
        private var rms = 0.26f
        private var animator: ValueAnimator? = null

        fun setLevel(level: Float) {
            rms = rms * 0.65f + level * 0.35f
            invalidate()
        }

        fun start() {
            animator?.cancel()
            animator = ValueAnimator.ofFloat(0.92f, 1.06f).apply {
                duration = 1200L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                addUpdateListener {
                    pulse = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun stop() {
            animator?.cancel()
            animator = null
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val intensity = ((0.30f + rms * 0.14f) * pulse).coerceIn(0.24f, 0.48f)
            val edgeRadius = maxOf(h * 0.38f, w * 0.65f)
            val centerRadius = maxOf(h * 0.32f, w * 0.58f)

            // 1. Full-screen uniform cool-gray dim scrim
            canvas.drawRect(0f, 0f, w, h, scrimPaint)

            // 2. Soft vertical bottom wash sweeping into lower ~35-40% of viewport
            paint.shader = android.graphics.LinearGradient(
                0f,
                0f,
                0f,
                h,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.TRANSPARENT,
                    Color.argb((intensity * 0.22f * 255).toInt(), 143, 168, 255),
                    Color.argb((intensity * 0.46f * 255).toInt(), 168, 148, 255),
                    Color.argb((intensity * 0.62f * 255).toInt(), 154, 180, 255),
                ),
                floatArrayOf(0f, 0.56f, 0.76f, 0.90f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, h, paint)

            // 3. Left & bottom-left periwinkle / sky blue lobe
            paint.shader = RadialGradient(
                w * 0.08f,
                h * 0.93f,
                edgeRadius,
                intArrayOf(
                    Color.argb((intensity * 0.95f * 255).toInt(), 92, 158, 255),
                    Color.argb((intensity * 0.48f * 255).toInt(), 122, 174, 255),
                    Color.argb((intensity * 0.12f * 255).toInt(), 122, 174, 255),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.45f, 0.80f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, h, paint)

            // 4. Center soft violet / lavender lobe
            paint.shader = RadialGradient(
                w * 0.50f,
                h * 0.97f,
                centerRadius,
                intArrayOf(
                    Color.argb((intensity * 0.80f * 255).toInt(), 166, 140, 255),
                    Color.argb((intensity * 0.34f * 255).toInt(), 182, 155, 255),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.50f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, h, paint)

            // 5. Right & bottom-right warm peach / pale coral lobe
            paint.shader = RadialGradient(
                w * 0.92f,
                h * 0.93f,
                edgeRadius,
                intArrayOf(
                    Color.argb((intensity * 0.85f * 255).toInt(), 245, 166, 184),
                    Color.argb((intensity * 0.42f * 255).toInt(), 248, 185, 166),
                    Color.argb((intensity * 0.10f * 255).toInt(), 230, 168, 215),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.45f, 0.80f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, h, paint)
        }
    }

    private class BixbyEqualizerView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var phase = 0f
        private var rms = 0.32f
        private var animator: ValueAnimator? = null
        private val barColors = intArrayOf(
            0xFF4B9BFF.toInt(), // ONEUI-OK: Bixby blue equalizer
            0xFF2B74F6.toInt(), // ONEUI-OK: Bixby blue equalizer
            0xFF3E68F5.toInt(), // ONEUI-OK: Bixby blue equalizer
            0xFF5BA8FF.toInt(), // ONEUI-OK: Bixby blue equalizer
        )
        private val offsets = floatArrayOf(0f, 1.3f, 2.6f, 3.9f)
        private val weights = floatArrayOf(0.68f, 1.0f, 0.88f, 0.62f)

        fun setLevel(level: Float) {
            rms = rms * 0.45f + level * 0.55f
            invalidate()
        }

        fun start() {
            animator?.cancel()
            animator = ValueAnimator.ofFloat(0f, (2.0 * Math.PI).toFloat()).apply {
                duration = 1100L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    phase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun stop() {
            animator?.cancel()
            animator = null
        }

        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            val barW = 3.5f * d
            val gap = 3.5f * d
            val totalW = barW * 4f + gap * 3f
            val startX = (width - totalW) / 2f
            val centerY = height / 2f

            for (i in 0 until 4) {
                val osc = 0.5f + 0.5f * sin((phase + offsets[i]).toDouble()).toFloat()
                val h = (8f + rms * 18f * weights[i] * (0.45f + 0.55f * osc)).coerceIn(8f, 25f) * d
                val left = startX + i * (barW + gap)
                rect.set(left, centerY - h / 2f, left + barW, centerY + h / 2f)
                paint.color = barColors[i]
                canvas.drawRoundRect(rect, barW / 2f, barW / 2f, paint)
            }
        }
    }

    companion object {
        private const val TAG = "BixbyVoiceOverlay"
    }
}
