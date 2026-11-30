package com.chtai.assistant

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.content.Intent
import android.os.Build

class JarvisNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName == packageName) return
        val extras = sbn.notification.extras
        val title = extras.getCharSequence("android.title")?.toString().orEmpty()
        val text = (extras.getCharSequence("android.text") ?: extras.getCharSequence("android.bigText"))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val app = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString() }
            catch (_: Exception) { sbn.packageName }
        sendBroadcast(Intent(DynamicIslandService.ACTION_NOTIFICATION).setPackage(packageName)
            .putExtra(DynamicIslandService.EXTRA_APP, app)
            .putExtra(DynamicIslandService.EXTRA_TITLE, title)
            .putExtra(DynamicIslandService.EXTRA_TEXT, text)
            .putExtra(DynamicIslandService.EXTRA_CONTENT_INTENT, sbn.notification.contentIntent))
    }
}
