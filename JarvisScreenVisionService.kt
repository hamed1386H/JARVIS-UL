package com.chtai.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.content.Context
import android.provider.Settings
import android.text.TextUtils

/** Consent-based screen understanding through Android's accessibility tree. No screenshots are stored. */
class JarvisScreenVisionService : AccessibilityService() {
    private val store by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = serviceInfo.apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            notificationTimeout = 500
        }
        captureCurrentWindow()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.packageName?.toString() == packageName) return
        captureCurrentWindow()
    }

    private fun captureCurrentWindow() {
        val root = rootInActiveWindow ?: return
        try {
            val lines = mutableListOf<String>()
            collect(root, lines, 0)
            val snapshot = lines.distinct().take(100).joinToString("\n").take(10000)
            store.edit()
                .putString(KEY_PACKAGE, root.packageName?.toString().orEmpty())
                .putString(KEY_SNAPSHOT, snapshot)
                .putLong(KEY_CAPTURED_AT, System.currentTimeMillis())
                .apply()
        } catch (_: Exception) {
        } finally {
            try { root.recycle() } catch (_: Exception) { }
        }
    }

    private fun collect(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (depth > 18 || out.size >= 140) return
        val isPassword = node.isPassword
        if (!isPassword) {
            val text = node.text?.toString()?.trim().orEmpty()
            val description = node.contentDescription?.toString()?.trim().orEmpty()
            val label = when {
                text.isNotBlank() -> text
                description.isNotBlank() -> description
                else -> ""
            }
            if (label.isNotBlank()) out.add(label.take(160))
        }
        for (i in 0 until node.childCount) {
            val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
            try { collect(child, out, depth + 1) } finally {
                try { child.recycle() } catch (_: Exception) { }
            }
        }
    }

    override fun onInterrupt() {}

    companion object {
        const val PREFS = "jarvis_screen_vision"
        const val KEY_PACKAGE = "package"
        const val KEY_SNAPSHOT = "snapshot"
        const val KEY_CAPTURED_AT = "captured_at"

        fun isEnabled(context: Context): Boolean {
            val expected = context.packageName + "/" + JarvisScreenVisionService::class.java.name
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            return enabled.split(':').any { TextUtils.equals(it, expected) }
        }

        fun latestSnapshot(context: Context): String {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val app = p.getString(KEY_PACKAGE, "").orEmpty()
            val text = p.getString(KEY_SNAPSHOT, "").orEmpty()
            if (text.isBlank()) return "از صفحه فعلی متنی دریافت نشده است. برنامه‌ای باز کن و دوباره فرمان بده."
            return ("برنامه: " + app + "\n" + text).take(7000)
        }
    }
}
