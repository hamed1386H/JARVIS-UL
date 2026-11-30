package com.chtai.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

class DynamicIslandService : Service() {
    private var windowManager: WindowManager? = null
    private var island: TextView? = null
    private val modeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val label = intent?.getStringExtra(EXTRA_LABEL) ?: return
            island?.text = label
            val color = intent.getIntExtra(EXTRA_COLOR, Color.rgb(115, 91, 225))
            (island?.background as? GradientDrawable)?.setStroke(2, color)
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
        val filter = IntentFilter(ACTION_MODE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(modeReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(modeReceiver, filter)
    }

    private fun showIsland() {
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        island = TextView(this).apply {
            text = "●  JARVIS  ·  آماده‌باش"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(226, 225, 255))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(34, 15, 34, 15)
            background = GradientDrawable().apply {
                setColor(Color.rgb(8, 8, 25))
                cornerRadius = 100f
                setStroke(2, Color.rgb(115, 91, 225))
            }
            elevation = 18f
            setOnClickListener {
                val launch = Intent(this@DynamicIslandService, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(launch)
            }
        }
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (resources.displayMetrics.density * 12).toInt()
        }
        try { windowManager?.addView(island, params) } catch (_: Exception) { stopSelf() }
    }

    override fun onDestroy() {
        try { island?.let { windowManager?.removeView(it) } } catch (_: Exception) { }
        try { unregisterReceiver(modeReceiver) } catch (_: Exception) { }
        island = null
        windowManager = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "jarvis_dynamic_island"
        private const val NOTIFICATION_ID = 8418
        const val ACTION_MODE = "com.chtai.assistant.DYNAMIC_ISLAND_MODE"
        const val EXTRA_LABEL = "label"
        const val EXTRA_COLOR = "color"
    }
}
