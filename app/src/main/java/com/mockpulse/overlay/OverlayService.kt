package com.mockpulse.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

class OverlayService : Service() {
    private lateinit var windowManager: WindowManager
    private lateinit var rootView: LinearLayout
    private lateinit var bubbleView: TextView
    private lateinit var panelView: LinearLayout
    private lateinit var timerText: TextView
    private lateinit var statusText: TextView
    private lateinit var toggleBtn: Button

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val handler = Handler(Looper.getMainLooper())
    private var running = false

    // Monotonic hardware clock (zero drift)
    private var accumulatedTotalMs = 0L
    private var sessionStartElapsed = 0L
    private var lastChangeElapsed = 0L

    private var lastSamplePixels: IntArray? = null
    private var autoCapturedCount = 0
    private val capturedLogs = JSONArray()
    private lateinit var sessionDir: File

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (running) {
                val now = SystemClock.elapsedRealtime()
                val totalSec = (accumulatedTotalMs + (now - sessionStartElapsed)) / 1000L
                timerText.text = formatTime(totalSec)
                statusText.text = "Auto-grasped: $autoCapturedCount screens"
                handler.postDelayed(this, 500L)
            }
        }
    }

    private val captureRunnable = object : Runnable {
        override fun run() {
            if (running) {
                inspectCurrentScreen()
                handler.postDelayed(this, 1500L)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()
        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("RESULT_DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("RESULT_DATA")
        }

        if (resultCode == Activity.RESULT_OK && resultData != null && mediaProjection == null) {
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mpManager.getMediaProjection(resultCode, resultData)
            setupVirtualDisplay()
        }
        return START_NOT_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        sessionDir = File(cacheDir, "mockpulse_session_${System.currentTimeMillis()}").apply { mkdirs() }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 320
        }

        rootView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        bubbleView = TextView(this).apply {
            text = "⚡"
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF7C3AED.toInt())
            }
            val size = (56 * resources.displayMetrics.density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size)
        }

        panelView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(32, 24, 32, 24)
            background = GradientDrawable().apply {
                cornerRadius = 36f
                setColor(0xF50F172A.toInt())
                setStroke(3, 0xFF6366F1.toInt())
            }
        }

        val header = TextView(this).apply {
            text = "⚡ MockPulse Auto"
            textSize = 14f
            setTextColor(0xFFE2E8F0.toInt())
        }

        timerText = TextView(this).apply {
            text = "00:00"
            textSize = 28f
            setTextColor(0xFF38BDF8.toInt())
            setPadding(0, 6, 0, 2)
        }

        statusText = TextView(this).apply {
            text = "Ready (Zero-tap mode)"
            textSize = 12f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, 0, 0, 12)
        }

        toggleBtn = Button(this).apply {
            text = "Start Auto-Capture"
            setBackgroundColor(0xFF10B981.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener {
                val now = SystemClock.elapsedRealtime()
                if (!running) {
                    running = true
                    sessionStartElapsed = now
                    lastChangeElapsed = now
                    text = "Pause"
                    setBackgroundColor(0xFFEF4444.toInt())
                    setBubbleColor(0xFF10B981.toInt())
                    handler.post(tickRunnable)
                    handler.post(captureRunnable)
                    // Auto-minimize so the mock screen is completely clear
                    panelView.visibility = View.GONE
                    bubbleView.visibility = View.VISIBLE
                } else {
                    running = false
                    accumulatedTotalMs += (now - sessionStartElapsed)
                    text = "Resume"
                    setBackgroundColor(0xFF10B981.toInt())
                    setBubbleColor(0xFF7C3AED.toInt())
                    handler.removeCallbacks(tickRunnable)
                    handler.removeCallbacks(captureRunnable)
                }
            }
        }

        val copyJsonBtn = Button(this).apply {
            text = "Stop & Copy Session JSON"
            setBackgroundColor(0xFF0D9488.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener {
                running = false
                handler.removeCallbacks(tickRunnable)
                handler.removeCallbacks(captureRunnable)
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                Toast.makeText(this@OverlayService, "Finalizing AI report...", Toast.LENGTH_SHORT).show()
                finalizeWithAiObserver { finalJson ->
                    handler.post {
                        clipboard.setPrimaryClip(ClipData.newPlainText("MockPulse JSON", finalJson))
                        Toast.makeText(this@OverlayService, "Copied AI-analyzed mock report!", Toast.LENGTH_LONG).show()
                    }
                }
                
                
            }
        }

        val minBtn = Button(this).apply {
            text = "Minimize Bubble"
            setOnClickListener {
                panelView.visibility = View.GONE
                bubbleView.visibility = View.VISIBLE
            }
        }

        val closeBtn = Button(this).apply {
            text = "Close Overlay"
            setOnClickListener { stopSelf() }
        }

        panelView.addView(header)
        panelView.addView(timerText)
        panelView.addView(statusText)
        panelView.addView(toggleBtn)
        panelView.addView(copyJsonBtn)
        panelView.addView(minBtn)
        panelView.addView(closeBtn)

        rootView.addView(bubbleView)
        rootView.addView(panelView)

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        bubbleView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    windowManager.updateViewLayout(rootView, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        bubbleView.visibility = View.GONE
                        panelView.visibility = View.VISIBLE
                    }
                    true
                }
                else -> false
            }
        }

        windowManager.addView(rootView, params)
    }

   
    private fun setupVirtualDisplay() {
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { stopSelf() }
            }
        }, handler)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        // Downscale width/height by 2 for ultra-fast, low-memory capture
        val width = (metrics.widthPixels / 2).coerceAtLeast(360)
        val height = (metrics.heightPixels / 2).coerceAtLeast(640)

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "MockPulseAutoCapture",
            width,
            height,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            handler
        )
    }

    private fun inspectCurrentScreen() {
        val image = imageReader?.acquireLatestImage() ?: return
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val bitmap = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(buffer)

            // Sample a tiny 16x16 grid to detect whether the question changed
            val tiny = Bitmap.createScaledBitmap(bitmap, 16, 16, false)
            val currentPixels = IntArray(256)
            tiny.getPixels(currentPixels, 0, 16, 0, 0, 16, 16)
            tiny.recycle()

            if (isScreenSignificantlyDifferent(lastSamplePixels, currentPixels)) {
                val now = SystemClock.elapsedRealtime()
                val durationMs = now - lastChangeElapsed
                lastChangeElapsed = now
                lastSamplePixels = currentPixels
                autoCapturedCount++

                val outFile = File(sessionDir, "q_${autoCapturedCount}.jpg")
                FileOutputStream(outFile).use { fos ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 70, fos)
                }

val baos = java.io.ByteArrayOutputStream()
bitmap.compress(Bitmap.CompressFormat.JPEG, 70, baos)
val base64Image = android.util.Base64.encodeToString(baos.toByteArray(), android.util.Base64.NO_WRAP)

sendFrameToAiObserver(
    qNum = autoCapturedCount,
    imageBase64 = base64Image,
    timeSpentSec = (durationMs / 1000L).toInt()
)
    
                capturedLogs.put(JSONObject().apply {
                    put("frame_index", autoCapturedCount)
                    put("file_path", outFile.absolutePath)
                    put("time_on_previous_seconds", durationMs / 1000.0)
                    put("timestamp_ms", now - sessionStartElapsed)
                })
            }
            bitmap.recycle()
        } finally {
            image.close()
        }
    }

    private fun isScreenSignificantlyDifferent(prev: IntArray?, curr: IntArray): Boolean {
        if (prev == null) return true
        var diffPixels = 0
        for (i in curr.indices) {
            val p = prev[i]
            val c = curr[i]
            val dr = abs(((p shr 16) and 0xFF) - ((c shr 16) and 0xFF))
            val dg = abs(((p shr 8) and 0xFF) - ((c shr 8) and 0xFF))
            val db = abs((p and 0xFF) - (c and 0xFF))
            if (dr + dg + db > 45) diffPixels++
        }
        // Trigger save if > 12% of the screen changed (new question / section switch)
        return diffPixels > 30
    }
        // Stores live AI-solved question objects returned silently during the mock
    private val observedQuestions = org.json.JSONArray()

    /**
     * Silently sends a captured frame to the Live AI Observer worker in the background.
     */
    private fun sendFrameToAiObserver(
        qNum: Int,
        imageBase64: String,
        timeSpentSec: Int,
        exam: String = "XAT"
    ) {
        AiObserverClient.observeQuestionAsync(
            qNum = qNum,
            exam = exam,
            imageBase64 = imageBase64,
            timeSpentSec = timeSpentSec
        ) { solvedQuestion ->
            if (solvedQuestion != null) {
                synchronized(observedQuestions) {
                    observedQuestions.put(solvedQuestion)
                }
            }
        }
    }

    /**
     * Called when the student taps STOP to finalize the accurate score, weak topics, and AI verdict.
     */
    private fun finalizeWithAiObserver(onReadyJson: (String) -> Unit) {
        val totalMs = if (running)
            accumulatedTotalMs + (SystemClock.elapsedRealtime() - sessionStartElapsed)
        else
            accumulatedTotalMs

        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val finalName = "Android AI Observed Mock ($today)"

        if (observedQuestions.length() == 0) {
            onReadyJson(buildSessionJson())
            return
        }

        AiObserverClient.finalizeMockAsync(
            name = finalName,
            exam = "XAT",
            questions = observedQuestions,
            totalDurationSec = totalMs / 1000.0
        ) { finalMock ->
            if (finalMock != null) {
                onReadyJson(finalMock.toString(2))
            } else {
                onReadyJson(buildSessionJson())
            }
        }
    }
    
    private fun buildSessionJson(): String {
        val totalMs = if (running)
            accumulatedTotalMs + (SystemClock.elapsedRealtime() - sessionStartElapsed)
        else
            accumulatedTotalMs

        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())

        return JSONObject().apply {
            put("source", "mockpulse-android-auto")
            put("name", "Android Auto Mock ($today)")
            put("score", 0)
            put("maxScore", autoCapturedCount.coerceAtLeast(100))
            put("date", today)
            put("total_duration_seconds", totalMs / 1000.0)
            put("auto_captured_frames", autoCapturedCount)
            put("frames", capturedLogs)
        }.toString(2)
    }


    private fun setBubbleColor(color: Int) {
        (bubbleView.background as? GradientDrawable)?.setColor(color)
    }

    private fun formatTime(totalSec: Long): String {
        val m = totalSec / 60L
        val s = totalSec % 60L
        return String.format("%02d:%02d", m, s)
    }

    private fun startForegroundNotification() {
        val channelId = "mockpulse_overlay_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "MockPulse Auto-Tracker",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, channelId)
        else
            Notification.Builder(this)

        val notification = builder
            .setContentTitle("MockPulse Auto-Capture Active")
            .setContentText("Silently tracking question changes in the background.")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        running = false
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(captureRunnable)
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        if (::rootView.isInitialized) windowManager.removeView(rootView)
    }
}
