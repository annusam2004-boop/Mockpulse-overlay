package com.mockpulse.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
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
import kotlin.math.abs

class OverlayService : Service() {
    private lateinit var windowManager: WindowManager
    private lateinit var rootView: LinearLayout
    private lateinit var bubbleView: TextView
    private lateinit var panelView: LinearLayout
    private lateinit var timerText: TextView
    private lateinit var questionText: TextView
    private lateinit var examBtn: Button
    private lateinit var sectionBtn: Button
    private lateinit var toggleBtn: Button

    private val handler = Handler(Looper.getMainLooper())
    private var running = false

    // Monotonic hardware clock (zero drift, unaffected by system clock changes)
    private var accumulatedTotalMs = 0L
    private var sessionStartElapsed = 0L
    private var questionStartElapsed = 0L
    private var accumulatedQuestionMs = 0L

    private var examMode = "XAT"
    private val sections = arrayOf("QADI", "DM", "VARC", "LRDI")
    private var sectionIndex = 0
    private var currentQuestion = 1

    private val questionLogs = JSONArray()

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (running) {
                val now = SystemClock.elapsedRealtime()
                val totalSec = (accumulatedTotalMs + (now - sessionStartElapsed)) / 1000L
                val qSec = (accumulatedQuestionMs + (now - questionStartElapsed)) / 1000L
                timerText.text = formatTime(totalSec)
                questionText.text = "Q$currentQuestion • ${sections[sectionIndex]} • ${formatTime(qSec)}"
                handler.postDelayed(this, 250L)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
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

        // Collapsed floating bubble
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

        // Expanded panel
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
            text = "⚡ MockPulse Live"
            textSize = 14f
            setTextColor(0xFFE2E8F0.toInt())
        }

        timerText = TextView(this).apply {
            text = "00:00"
            textSize = 28f
            setTextColor(0xFF38BDF8.toInt())
            setPadding(0, 6, 0, 2)
        }

        questionText = TextView(this).apply {
            text = "Q1 • QADI • 00:00"
            textSize = 13f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, 0, 0, 12)
        }

        examBtn = Button(this).apply {
            text = "Exam: $examMode"
            setBackgroundColor(0xFF312E81.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener {
                examMode = if (examMode == "XAT") "CAT" else "XAT"
                text = "Exam: $examMode"
            }
        }

        sectionBtn = Button(this).apply {
            text = "Section: ${sections[sectionIndex]}"
            setBackgroundColor(0xFF1E293B.toInt())
            setTextColor(0xFFC7D2FE.toInt())
            setOnClickListener {
                if (running) recordCurrentQuestionLap("section_switch")
                sectionIndex = (sectionIndex + 1) % sections.size
                text = "Section: ${sections[sectionIndex]}"
                questionText.text = "Q$currentQuestion • ${sections[sectionIndex]} • 00:00"
            }
        }

        toggleBtn = Button(this).apply {
            text = "Start Mock"
            setBackgroundColor(0xFF10B981.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener {
                val now = SystemClock.elapsedRealtime()
                if (!running) {
                    running = true
                    sessionStartElapsed = now
                    questionStartElapsed = now
                    text = "Pause Mock"
                    setBackgroundColor(0xFFEF4444.toInt())
                    setBubbleColor(0xFF10B981.toInt())
                    handler.post(tickRunnable)
                } else {
                    running = false
                    accumulatedTotalMs += (now - sessionStartElapsed)
                    accumulatedQuestionMs += (now - questionStartElapsed)
                    text = "Resume Mock"
                    setBackgroundColor(0xFF10B981.toInt())
                    setBubbleColor(0xFF7C3AED.toInt())
                    handler.removeCallbacks(tickRunnable)
                }
            }
        }

        val nextQBtn = Button(this).apply {
            text = "Next Question (Log Lap)"
            setBackgroundColor(0xFF4F46E5.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener {
                if (running) {
                    recordCurrentQuestionLap("next_question")
                    currentQuestion++
                    Toast.makeText(this@OverlayService, "Logged Q${currentQuestion - 1}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@OverlayService, "Start timer first", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val copyJsonBtn = Button(this).apply {
            text = "Copy Exact Session JSON"
            setBackgroundColor(0xFF0D9488.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener {
                if (running) recordCurrentQuestionLap("export_snapshot")
                val payload = buildSessionJson()
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("MockPulse JSON", payload))
                Toast.makeText(this@OverlayService, "Copied ${questionLogs.length()} entries!", Toast.LENGTH_SHORT).show()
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
        panelView.addView(questionText)
        panelView.addView(examBtn)
        panelView.addView(sectionBtn)
        panelView.addView(toggleBtn)
        panelView.addView(nextQBtn)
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

    private fun recordCurrentQuestionLap(reason: String) {
        val now = SystemClock.elapsedRealtime()
        val elapsedMs = accumulatedQuestionMs + (now - questionStartElapsed)
        val entry = JSONObject().apply {
            put("question_number", currentQuestion)
            put("section", sections[sectionIndex])
            put("time_spent_seconds", elapsedMs / 1000.0)
            put("event", reason)
        }
        questionLogs.put(entry)
        accumulatedQuestionMs = 0L
        questionStartElapsed = now
    }

    private fun buildSessionJson(): String {
        val totalMs = if (running)
            accumulatedTotalMs + (SystemClock.elapsedRealtime() - sessionStartElapsed)
        else
            accumulatedTotalMs

        return JSONObject().apply {
            put("source", "mockpulse-android-overlay")
            put("exam_mode", examMode)
            put("total_duration_seconds", totalMs / 1000.0)
            put("questions", questionLogs)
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
                "MockPulse Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, channelId)
        else
            Notification.Builder(this)

        val notification = builder
            .setContentTitle("MockPulse Overlay Active")
            .setContentText("Zero-drift mock tracker is running.")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notification)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        running = false
        handler.removeCallbacks(tickRunnable)
        if (::rootView.isInitialized) windowManager.removeView(rootView)
    }
}

