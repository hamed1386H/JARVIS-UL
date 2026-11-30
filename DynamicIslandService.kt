package com.chtai.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ComponentName
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.view.View
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

class DynamicIslandService : Service() {
    private var windowManager: WindowManager? = null
    private var island: LinearLayout? = null
    private var title: TextView? = null
    private var detail: TextView? = null
    private var mediaRow: LinearLayout? = null
    private var notificationPendingIntent: PendingIntent? = null
    private var answerCallPendingIntent: PendingIntent? = null
    private val recentNotifications = ArrayDeque<String>()
    private var params: WindowManager.LayoutParams? = null
    private val prefs by lazy { getSharedPreferences("cht_ai", Context.MODE_PRIVATE) }

    private val modeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_MODE -> {
                    title?.text = intent.getStringExtra(EXTRA_LABEL) ?: return
                    val color = intent.getIntExtra(EXTRA_COLOR, Color.rgb(115, 91, 225))
                    applyStyle(color)
                }
                ACTION_NOTIFICATION -> {
                    val app = intent.getStringExtra(EXTRA_APP).orEmpty()
                    val label = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                    val body = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                    answerCallPendingIntent = if (Build.VERSION.SDK_INT >= 33)
                        intent.getParcelableExtra(EXTRA_ANSWER_INTENT, PendingIntent::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_ANSWER_INTENT)
                    notificationPendingIntent = if (Build.VERSION.SDK_INT >= 33)
                        intent.getParcelableExtra(EXTRA_CONTENT_INTENT, PendingIntent::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_CONTENT_INTENT)
                    val summary = listOf(app, label, body).filter { it.isNotBlank() }.joinToString(" · ")
                    if (summary.isNotBlank()) {
                        recentNotifications.addFirst(summary)
                        while (recentNotifications.size > 4) recentNotifications.removeLast()
                    }
                    title?.text = if (app.isBlank()) "اعلان جدید" else app
                    (island?.tag as? TextView)?.visibility =
                        if (answerCallPendingIntent != null) View.VISIBLE else View.GONE
                    detail?.text = recentNotifications.joinToString("\n")
                    detail?.visibility = if (detail?.text.isNullOrBlank()) android.view.View.GONE else android.view.View.VISIBLE
                    applyStyle(prefs.getInt(KEY_COLOR, Color.rgb(115, 91, 225)))
                }
                ACTION_STYLE -> applyStyle(prefs.getInt(KEY_COLOR, Color.rgb(115, 91, 225)))
                ACTION_MEDIA_REFRESH -> refreshMediaInfo()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "JARVIS floating status", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0))
        val notification = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        startForeground(NOTIFICATION_ID, notification.setContentTitle("JARVIS فعال است")
            .setContentText("نمایشگر شناور وضعیت آماده‌به‌کار است")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(open).setOngoing(true).build())
        showIsland()
        val filter = IntentFilter().apply { addAction(ACTION_MODE); addAction(ACTION_NOTIFICATION); addAction(ACTION_STYLE); addAction(ACTION_MEDIA_REFRESH) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(modeReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(modeReceiver, filter)
    }

    private fun showIsland() {
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        title = TextView(this).apply {
            text = "●  JARVIS  ·  آماده‌باش"
            textSize = 12f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(226, 225, 255))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        detail = TextView(this).apply {
            textSize = 10f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(180, 190, 220))
            maxLines = 2
            visibility = android.view.View.GONE
        }
        island = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(34, 15, 34, 15)
            addView(title, LinearLayout.LayoutParams(-1, -2))
            addView(detail, LinearLayout.LayoutParams(-1, -2))
            mediaRow = LinearLayout(this@DynamicIslandService).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                visibility = View.GONE
                fun control(symbol: String, action: () -> Unit) = TextView(this@DynamicIslandService).apply {
                    text = symbol; textSize = 16f; gravity = Gravity.CENTER
                    setTextColor(Color.WHITE); setPadding(18, 5, 18, 5)
                    setOnClickListener { action() }
                }
                addView(control("⏮") { sendMediaCommand { it.transportControls.skipToPrevious() } })
                addView(control("▶/Ⅱ") { sendMediaCommand { controller ->
                    val state = controller.playbackState?.state
                    if (state == android.media.session.PlaybackState.STATE_PLAYING ||
                        state == android.media.session.PlaybackState.STATE_BUFFERING) controller.transportControls.pause()
                    else controller.transportControls.play()
                } })
                addView(control("⏭") { sendMediaCommand { it.transportControls.skipToNext() } })
            }
            addView(mediaRow, LinearLayout.LayoutParams(-1, -2))
            val answerButton = TextView(this@DynamicIslandService).apply {
                text = "پاسخ به تماس"
                textSize = 12f; gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(12, 8, 12, 8)
                visibility = View.GONE
                setOnClickListener {
                    try { answerCallPendingIntent?.send() } catch (_: Exception) {
                        detail?.text = "پاسخ تماس توسط اعلان این برنامه پشتیبانی نشد."
                        detail?.visibility = View.VISIBLE
                    }
                }
            }
            tag = answerButton
            addView(answerButton, LinearLayout.LayoutParams(-1, -2))
            elevation = 18f
            setOnClickListener {
                try {
                    notificationPendingIntent?.send()
                    if (notificationPendingIntent != null) return@setOnClickListener
                } catch (_: Exception) { }
                val launch = Intent(this@DynamicIslandService, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(launch)
            }
        }
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = prefs.getInt(KEY_X, 0); y = prefs.getInt(KEY_Y, (resources.displayMetrics.density * 12).toInt())
        }
        applyStyle(prefs.getInt(KEY_COLOR, Color.rgb(115, 91, 225)))
        try { windowManager?.addView(island, params); refreshMediaInfo() } catch (_: Exception) { stopSelf() }
    }

    private fun activeMediaController(): MediaController? {
        return try {
            val manager = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
            val sessions = manager.getActiveSessions(ComponentName(this, JarvisNotificationListener::class.java))
            sessions.firstOrNull { it.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING }
                ?: sessions.firstOrNull()
        } catch (_: SecurityException) { null } catch (_: Exception) { null }
    }

    private fun sendMediaCommand(command: (MediaController) -> Unit) {
        val controller = activeMediaController()
        if (controller == null) {
            detail?.text = "برای کنترل موسیقی، دسترسی اعلان‌ها را فعال کن و یک پخش‌کننده باز کن."
            detail?.visibility = View.VISIBLE
            return
        }
        try { command(controller); refreshMediaInfo() } catch (_: Exception) {
            detail?.text = "کنترل رسانه در این پخش‌کننده پشتیبانی نمی‌شود."
            detail?.visibility = View.VISIBLE
        }
    }

    private fun refreshMediaInfo() {
        val controller = activeMediaController()
        if (controller == null) {
            mediaRow?.visibility = View.GONE
            return
        }
        val metadata = controller.metadata
        val artist = metadata?.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
        val track = metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        detail?.text = listOf(track, artist).filter { it.isNotBlank() }.joinToString(" — ")
        detail?.visibility = if (detail?.text.isNullOrBlank()) View.GONE else View.VISIBLE
        mediaRow?.visibility = View.VISIBLE
    }

    private fun applyStyle(color: Int) {
        val scale = prefs.getInt(KEY_SCALE, 100).coerceIn(70, 160) / 100f
        val opacity = prefs.getInt(KEY_OPACITY, 95).coerceIn(30, 100) / 100f
        island?.setPadding((34 * scale).toInt(), (15 * scale).toInt(), (34 * scale).toInt(), (15 * scale).toInt())
        title?.textSize = 12f * scale
        detail?.textSize = 10f * scale
        (island?.background as? GradientDrawable)?.setStroke(2, color)
        island?.background = GradientDrawable().apply {
            setColor(Color.argb((245 * opacity).toInt(), 8, 8, 25))
            cornerRadius = 100f
            setStroke(2, color)
        }
        params?.let { lp ->
            lp.x = prefs.getInt(KEY_X, lp.x)
            lp.y = prefs.getInt(KEY_Y, lp.y)
            try { windowManager?.updateViewLayout(island, lp) } catch (_: Exception) { }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        try { island?.let { windowManager?.removeView(it) } } catch (_: Exception) { }
        try { unregisterReceiver(modeReceiver) } catch (_: Exception) { }
        island = null; windowManager = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "jarvis_dynamic_island"
        private const val NOTIFICATION_ID = 8418
        const val ACTION_MODE = "com.chtai.assistant.DYNAMIC_ISLAND_MODE"
        const val ACTION_NOTIFICATION = "com.chtai.assistant.DYNAMIC_ISLAND_NOTIFICATION"
        const val ACTION_STYLE = "com.chtai.assistant.DYNAMIC_ISLAND_STYLE"
        const val ACTION_MEDIA_REFRESH = "com.chtai.assistant.DYNAMIC_ISLAND_MEDIA_REFRESH"
        const val EXTRA_LABEL = "label"
        const val EXTRA_COLOR = "color"
        const val EXTRA_APP = "app"
        const val EXTRA_TITLE = "title"
        const val EXTRA_TEXT = "text"
        const val EXTRA_CONTENT_INTENT = "content_intent"
        const val EXTRA_ANSWER_INTENT = "answer_intent"
        const val KEY_COLOR = "island_color"
        const val KEY_SCALE = "island_scale"
        const val KEY_OPACITY = "island_opacity"
        const val KEY_X = "island_x"
        const val KEY_Y = "island_y"
    }
}
