package com.chtai.assistant

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat

/** Posts a reminder; the user must confirm before JARVIS executes its command. */
class JarvisRoutineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            try {
                val store = JarvisRoutineStore(context)
                if (FeatureToggleStore(context).isEnabled(FeatureToggleStore.Feature.ROUTINE_AUTOMATION)) {
                    store.rescheduleAll()
                } else {
                    store.cancelAllAlarms()
                }
            } catch (_: Exception) { }
            return
        }
        if (intent?.action != JarvisRoutineStore.ACTION_FIRE) return
        if (!FeatureToggleStore(context).isEnabled(FeatureToggleStore.Feature.ROUTINE_AUTOMATION)) return
        val id = intent.getStringExtra(JarvisRoutineStore.EXTRA_ROUTINE_ID).orEmpty()
        if (id.isBlank()) return
        val routine = try { JarvisRoutineStore(context).all().firstOrNull { it.id == id } } catch (_: Exception) { null } ?: return
        val channelId = "jarvis_routines"
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(
                channelId, "یادآورهای JARVIS", NotificationManager.IMPORTANCE_DEFAULT
            ))
        }
        val open = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(JarvisRoutineStore.EXTRA_ROUTINE_ID, routine.id)
        }
        val pending = PendingIntent.getActivity(
            context, routine.id.hashCode(), open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("یادآور JARVIS")
            .setContentText("زمان اجرای یک فرمان برنامه‌ریزی‌شده رسیده؛ برای مشاهده و تأیید لمس کن.")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        manager.notify(routine.id.hashCode(), notification)
        try { JarvisRoutineStore(context).rescheduleAll() } catch (_: Exception) { }
        val islandPrefs = context.getSharedPreferences(DynamicIslandService.PREFS, Context.MODE_PRIVATE)
        if (islandPrefs.getBoolean(DynamicIslandService.KEY_ENABLED, false) && Settings.canDrawOverlays(context)) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, DynamicIslandService::class.java)
                        .setAction(DynamicIslandService.ACTION_UPDATE)
                        .putExtra(DynamicIslandService.EXTRA_MESSAGE, "یادآور روزانه آماده تأیید است")
                )
            } catch (_: Exception) { }
        }
    }
}
