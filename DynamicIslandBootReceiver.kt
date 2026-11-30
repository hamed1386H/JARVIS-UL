package com.chtai.assistant

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.content.ContextCompat

/** Best-effort restore after reboot; Android and OEM battery policy can still block it. */
class DynamicIslandBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences(DynamicIslandService.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(DynamicIslandService.KEY_ENABLED, false) ||
            !prefs.getBoolean(DynamicIslandService.KEY_AUTO_START, false) ||
            !Settings.canDrawOverlays(context)
        ) return
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, DynamicIslandService::class.java).setAction(DynamicIslandService.ACTION_START)
            )
        } catch (_: Exception) {
            // The user can restart it from the dedicated settings screen.
        }
    }
}
