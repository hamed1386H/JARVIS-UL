package com.chtai.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.DownloadManager
import android.animation.ValueAnimator
import android.view.animation.AccelerateDecelerateInterpolator
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat

/**
 * Persistent, user-controlled floating JARVIS status pill.
 * The service is started only after the user enables it and grants overlay access.
 */
class DynamicIslandService : Service() {
    private val channelId = "jarvis_dynamic_island"
    private val notificationId = 7810
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private var windowManager: WindowManager? = null
    private var islandView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var expanded = false
    private var currentMessage = "آماده‌به‌کار"
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var initialX = 0
    private var initialY = 0
    private var dragMoved = false
    private var lastTapAt = 0L
    private var pulseAnimator: ValueAnimator? = null
    private var pulseDuration = -1L
    private val gestureHandler = Handler(Looper.getMainLooper())
    private var longPressTriggered = false
    private var activeDownloadId = -1L
    private val downloadProgressHandler = Handler(Looper.getMainLooper())
    private val downloadProgressRunnable = object : Runnable {
        override fun run() {
            if (activeDownloadId <= 0L) return
            try {
                val manager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
                manager.query(DownloadManager.Query().setFilterById(activeDownloadId)).use { cursor ->
                    if (!cursor.moveToFirst()) {
                        activeDownloadId = -1L
                        prefs.edit().putBoolean(KEY_STATUS_DOWNLOAD, false).remove(KEY_ACTIVE_DOWNLOAD_ID).apply()
                        return
                    }
                    val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    val done = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    if (status == DownloadManager.STATUS_SUCCESSFUL || status == DownloadManager.STATUS_FAILED) {
                        currentMessage = if (status == DownloadManager.STATUS_SUCCESSFUL) "دانلود کامل شد" else "دانلود ناموفق بود"
                        prefs.edit().putBoolean(KEY_STATUS_DOWNLOAD, false).remove(KEY_ACTIVE_DOWNLOAD_ID).apply()
                        activeDownloadId = -1L
                        renderOverlay()
                        return
                    }
                    if (total > 0L) currentMessage = "دانلود: " + ((done * 100L / total).coerceIn(0L, 100L)) + "%"
                    renderOverlay()
                }
            } catch (_: Exception) { }
            if (activeDownloadId > 0L) downloadProgressHandler.postDelayed(this, 1000L)
        }
    }
    private val longPressAction = Runnable { longPressTriggered = true; openIslandSettings() }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                prefs.edit().putBoolean(KEY_ENABLED, false).apply()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                currentMessage = intent.getStringExtra(EXTRA_MESSAGE)?.take(180)
                    ?.ifBlank { currentMessage } ?: currentMessage
                if (intent.hasExtra(EXTRA_AI_ACTIVE)) prefs.edit().putBoolean(KEY_STATUS_AI, intent.getBooleanExtra(EXTRA_AI_ACTIVE, false)).apply()
                if (intent.hasExtra(EXTRA_MIC_ACTIVE)) prefs.edit().putBoolean(KEY_STATUS_MIC, intent.getBooleanExtra(EXTRA_MIC_ACTIVE, false)).apply()
                if (intent.hasExtra(EXTRA_MUSIC_ACTIVE)) prefs.edit().putBoolean(KEY_STATUS_MUSIC, intent.getBooleanExtra(EXTRA_MUSIC_ACTIVE, false)).apply()
                if (intent.hasExtra(EXTRA_DOWNLOAD_ACTIVE)) {
                    val active = intent.getBooleanExtra(EXTRA_DOWNLOAD_ACTIVE, false)
                    prefs.edit().putBoolean(KEY_STATUS_DOWNLOAD, active).apply()
                    if (active) {
                        activeDownloadId = intent.getLongExtra(EXTRA_DOWNLOAD_ID, -1L)
                        prefs.edit().putLong(KEY_ACTIVE_DOWNLOAD_ID, activeDownloadId).apply()
                        downloadProgressHandler.removeCallbacks(downloadProgressRunnable)
                        if (activeDownloadId > 0L) downloadProgressHandler.post(downloadProgressRunnable)
                    } else {
                        activeDownloadId = -1L
                        prefs.edit().remove(KEY_ACTIVE_DOWNLOAD_ID).apply()
                        downloadProgressHandler.removeCallbacks(downloadProgressRunnable)
                    }
                }
            }
        }

        startAsForeground()
        if (!prefs.getBoolean(KEY_ENABLED, false) || !Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureOverlay()
        activeDownloadId = prefs.getLong(KEY_ACTIVE_DOWNLOAD_ID, -1L)
        if (activeDownloadId > 0L && prefs.getBoolean(KEY_STATUS_DOWNLOAD, false)) {
            downloadProgressHandler.removeCallbacks(downloadProgressRunnable)
            downloadProgressHandler.post(downloadProgressRunnable)
        }
        renderOverlay()
        isRunning = islandView != null
        return START_STICKY
    }

    private fun startAsForeground() {
        val openIntent = Intent(this, DynamicIslandSettingsActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 7811, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val controlsIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("open_feature_center", true)
        }
        val controlsPending = PendingIntent.getActivity(
            this, 7813, controlsIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, DynamicIslandService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 7812, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("JARVIS Dynamic Island")
            .setContentText("جزیره شناور فعال است؛ برای تنظیمات لمس کن")
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_manage, "کنترل همه قابلیت‌ها", controlsPending)
            .addAction(android.R.drawable.ic_media_pause, "خاموش کردن جزیره", stopPending)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                notificationId,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(notificationId, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                channelId, "جزیره شناور JARVIS", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "اعلان دائمی برای کنترل جزیره شناور JARVIS"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun ensureOverlay() {
        if (islandView != null || !Settings.canDrawOverlays(this)) return
        val view = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            maxWidth = dp(340)
            minWidth = dp(142)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            elevation = dp(12).toFloat()
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(28).toFloat()
                setColor(prefs.getInt(KEY_BG_COLOR, Color.rgb(8, 10, 20)))
                setStroke(dp(1), prefs.getInt(KEY_ACCENT_COLOR, Color.rgb(0, 220, 150)))
            }
            setOnClickListener {
                expanded = !expanded
                renderOverlay()
            }
            setOnLongClickListener {
                try {
                    startActivity(Intent(this@DynamicIslandService, DynamicIslandSettingsActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) { }
                true
            }
            setOnTouchListener { touchedView, event ->
                if (!prefs.getBoolean(KEY_DRAG, true)) return@setOnTouchListener false
                val params = this@DynamicIslandService.layoutParams ?: return@setOnTouchListener false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        dragStartX = event.rawX
                        dragStartY = event.rawY
                        initialX = params.x
                        initialY = params.y
                        dragMoved = false
                        longPressTriggered = false
                        gestureHandler.removeCallbacks(longPressAction)
                        gestureHandler.postDelayed(longPressAction, 650L)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - dragStartX).toInt()
                        val dy = (event.rawY - dragStartY).toInt()
                        if (kotlin.math.abs(dx) > dp(5) || kotlin.math.abs(dy) > dp(5)) {
                            dragMoved = true
                            gestureHandler.removeCallbacks(longPressAction)
                            params.x = initialX + dx
                            params.y = (initialY + dy).coerceAtLeast(dp(4))
                            try { windowManager?.updateViewLayout(touchedView, params) } catch (_: Exception) { }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        gestureHandler.removeCallbacks(longPressAction)
                        if (!dragMoved && !longPressTriggered) {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (expanded && lastTapAt > 0L && now - lastTapAt < 450L) {
                                lastTapAt = 0L
                                openFeatureCenter()
                            } else {
                                lastTapAt = now
                                touchedView.performClick()
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        gestureHandler.removeCallbacks(longPressAction)
                        true
                    }
                    else -> true
                }
            }
        }
        @Suppress("DEPRECATION")
        val type = if (Build.VERSION.SDK_INT >= 26)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(8)
        }
        try {
            windowManager?.addView(view, params)
            islandView = view
            layoutParams = params
            updatePulseAnimation()
        } catch (_: Exception) {
            islandView = null
            layoutParams = null
            stopSelf()
        }
    }

    private fun openIslandSettings() {
        try {
            startActivity(Intent(this, DynamicIslandSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) { }
    }

    private fun openFeatureCenter() {
        try {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("open_feature_center", true))
        } catch (_: Exception) { }
    }

    private fun renderOverlay() {
        val view = islandView ?: return
        val showText = prefs.getBoolean(KEY_SHOW_TEXT, true)
        val parts = mutableListOf("JARVIS")
        if (prefs.getBoolean(KEY_SHOW_AI, true) && prefs.getBoolean(KEY_STATUS_AI, false)) parts.add("هوش فعال")
        if (prefs.getBoolean(KEY_SHOW_WAVE, true) && prefs.getBoolean(KEY_STATUS_MIC, false)) parts.add("میکروفون فعال")
        if (prefs.getBoolean(KEY_SHOW_MUSIC, true) && prefs.getBoolean(KEY_STATUS_MUSIC, false)) parts.add("موسیقی در حال پخش")
        if (prefs.getBoolean(KEY_SHOW_DOWNLOADS, true) && prefs.getBoolean(KEY_STATUS_DOWNLOAD, false)) parts.add("دانلود فعال")
        val summary = parts.joinToString("  •  ")
        view.text = if (!expanded) {
            if (showText) "●  $summary" else "●  JARVIS"
        } else {
            buildString {
                append("●  JARVIS")
                if (showText) append("\n").append(currentMessage)
                if (prefs.getBoolean(KEY_SHOW_AI, true)) append("\n").append("هوش مصنوعی: ").append(if (prefs.getBoolean(KEY_STATUS_AI, false)) "فعال" else "غیرفعال")
                if (prefs.getBoolean(KEY_SHOW_WAVE, true)) append("\n").append("میکروفون: ").append(if (prefs.getBoolean(KEY_STATUS_MIC, false)) "فعال" else "غیرفعال")
                if (prefs.getBoolean(KEY_SHOW_MUSIC, true)) append("\n").append("موسیقی: ").append(if (prefs.getBoolean(KEY_STATUS_MUSIC, false)) "در حال پخش" else "متوقف")
                if (prefs.getBoolean(KEY_SHOW_DOWNLOADS, true)) append("\n").append("دانلود: ").append(if (prefs.getBoolean(KEY_STATUS_DOWNLOAD, false)) "فعال" else "غیرفعال")
            }
        }
        val size = if (prefs.getBoolean(KEY_LARGE, false)) 16f else 12f
        view.textSize = size
        view.setPadding(
            dp(if (prefs.getBoolean(KEY_LARGE, false)) 22 else 18),
            dp(if (prefs.getBoolean(KEY_LARGE, false)) 14 else 10),
            dp(if (prefs.getBoolean(KEY_LARGE, false)) 22 else 18),
            dp(if (prefs.getBoolean(KEY_LARGE, false)) 14 else 10)
        )
        val configuredOpacity = prefs.getFloat(KEY_OPACITY, 1f).coerceIn(0.45f, 1f)
        view.alpha = configuredOpacity * if (prefs.getBoolean(KEY_DIM, false)) 0.78f else 1f
        (view.background as? GradientDrawable)?.apply {
            setColor(prefs.getInt(KEY_BG_COLOR, Color.rgb(8, 10, 20)))
            setStroke(dp(1), prefs.getInt(KEY_ACCENT_COLOR, Color.rgb(0, 220, 150)))
        }
        updatePulseAnimation()
    }

    private fun updatePulseAnimation() {
        val view = islandView ?: return
        val duration = prefs.getLong(KEY_ANIMATION_SPEED, 1400L).coerceIn(500L, 4000L)
        if (prefs.getBoolean(KEY_ANIMATION, true) && pulseAnimator?.isStarted == true && pulseDuration == duration) return
        pulseAnimator?.cancel()
        pulseAnimator = null
        pulseDuration = -1L
        if (!prefs.getBoolean(KEY_ANIMATION, true)) {
            val opacity = prefs.getFloat(KEY_OPACITY, 1f).coerceIn(0.45f, 1f)
            view.alpha = opacity * if (prefs.getBoolean(KEY_DIM, false)) 0.78f else 1f
            return
        }
        pulseDuration = duration
        val animator = ValueAnimator.ofFloat(0.82f, 1f).apply {
            this.duration = duration
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val opacity = prefs.getFloat(KEY_OPACITY, 1f).coerceIn(0.45f, 1f)
                view.alpha = opacity * (it.animatedValue as Float) *
                    if (prefs.getBoolean(KEY_DIM, false)) 0.78f else 1f
            }
        }
        pulseAnimator = animator
        animator.start()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        try {
            islandView?.let { windowManager?.removeView(it) }
        } catch (_: Exception) { }
        gestureHandler.removeCallbacksAndMessages(null)
        downloadProgressHandler.removeCallbacksAndMessages(null)
        pulseAnimator?.cancel()
        pulseAnimator = null
        islandView = null
        layoutParams = null
        isRunning = false
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        @Volatile var isRunning: Boolean = false
            private set
        const val PREFS = "jarvis_dynamic_island"
        const val KEY_ENABLED = "enabled"
        const val KEY_AUTO_START = "auto_start"
        const val KEY_SHOW_TEXT = "show_text"
        const val KEY_SHOW_WAVE = "show_wave"
        const val KEY_SHOW_MUSIC = "show_music"
        const val KEY_SHOW_DOWNLOADS = "show_downloads"
        const val KEY_SHOW_AI = "show_ai"
        const val KEY_DRAG = "drag_enabled"
        const val KEY_LARGE = "large_mode"
        const val KEY_DIM = "dim_mode"
        const val KEY_BG_COLOR = "background_color"
        const val KEY_ACCENT_COLOR = "accent_color"
        const val KEY_OPACITY = "opacity"
        const val KEY_ANIMATION = "pulse_animation"
        const val KEY_ANIMATION_SPEED = "animation_speed_ms"
        const val KEY_STATUS_AI = "status_ai_active"
        const val KEY_STATUS_MIC = "status_mic_active"
        const val KEY_STATUS_MUSIC = "status_music_active"
        const val KEY_STATUS_DOWNLOAD = "status_download_active"
        const val KEY_ACTIVE_DOWNLOAD_ID = "active_download_id"
        const val ACTION_START = "com.chtai.assistant.DYNAMIC_ISLAND_START"
        const val ACTION_STOP = "com.chtai.assistant.DYNAMIC_ISLAND_STOP"
        const val ACTION_UPDATE = "com.chtai.assistant.DYNAMIC_ISLAND_UPDATE"
        const val EXTRA_MESSAGE = "message"
        const val EXTRA_AI_ACTIVE = "ai_active"
        const val EXTRA_MIC_ACTIVE = "mic_active"
        const val EXTRA_MUSIC_ACTIVE = "music_active"
        const val EXTRA_DOWNLOAD_ACTIVE = "download_active"
        const val EXTRA_DOWNLOAD_ID = "download_id"
    }
}
