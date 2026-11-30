package com.chtai.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.content.Context
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.Base64
import java.io.ByteArrayOutputStream
import android.provider.Settings
import android.text.TextUtils

/** Consent-based screen understanding through Android's accessibility tree. No screenshots are stored. */
class JarvisScreenVisionService : AccessibilityService() {
    private val store by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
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
        if (event == null) return
        if (event.packageName?.toString() != packageName) lastExternalWindowId = event.windowId
        if (event.packageName?.toString() == packageName) return
        captureCurrentWindow()
    }

    private fun captureCurrentWindow() {
        if (!FeatureToggleStore(this).isEnabled(FeatureToggleStore.Feature.SCREEN_VISION)) return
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
        if (depth > 18 || out.size >= 140 || node.isPassword) return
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

    fun captureScreenshot(callback: (String?, String?) -> Unit) {
        if (!FeatureToggleStore(this).isEnabled(FeatureToggleStore.Feature.SCREEN_VISION)) {
            callback(null, "بینایی صفحه خاموش است.")
            return
        }
        if (Build.VERSION.SDK_INT < 30) {
            callback(null, "این نسخه اندروید از ثبت تصویر امن صفحه پشتیبانی نمی‌کند.")
            return
        }
        try {
            takeScreenshot(DisplayManager.DEFAULT_DISPLAY, mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        var bitmap: Bitmap? = null
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                            bitmap = hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            hardwareBitmap?.recycle()
                            screenshot.hardwareBuffer.close()
                            if (bitmap == null) {
                                callback(null, "ساخت تصویر از صفحه ناموفق بود.")
                                return
                            }
                            val output = ByteArrayOutputStream()
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 72, output)
                            val bytes = output.toByteArray()
                            if (bytes.size > 1_500_000) {
                                callback(null, "تصویر صفحه بیش از حد بزرگ است؛ ابتدا صفحه را ساده‌تر کن.")
                                return
                            }
                            callback(Base64.encodeToString(bytes, Base64.NO_WRAP), null)
                        } catch (e: Exception) {
                            try { screenshot.hardwareBuffer.close() } catch (_: Exception) { }
                            callback(null, "ثبت تصویر صفحه ناموفق بود: " + (e.message ?: "خطای نامشخص"))
                        } finally {
                            bitmap?.recycle()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        callback(null, "اندروید اجازه ثبت تصویر صفحه را نداد (کد " + errorCode + ").")
                    }
                })
        } catch (e: Exception) {
            callback(null, "درخواست تصویر صفحه ناموفق بود: " + (e.message ?: "خطای نامشخص"))
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile private var instance: JarvisScreenVisionService? = null

        fun requestScreenshot(callback: (String?, String?) -> Unit) {
            val service = instance
            if (service == null) callback(null, "سرویس خواندن صفحه فعال نیست.")
            else service.captureScreenshot(callback)
        }
        const val PREFS = "jarvis_screen_vision"
        const val KEY_PACKAGE = "package"
        const val KEY_SNAPSHOT = "snapshot"
        const val KEY_CAPTURED_AT = "captured_at"

        fun isEnabled(context: Context): Boolean {
            val expected = context.packageName + "/" + JarvisScreenVisionService::class.java.name
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            return enabled.split(':').any { TextUtils.equals(it, expected) }
        }

        fun typeTextInFocusedField(text: String): Boolean {
            if (text.isBlank() || text.length > 2000) return false
            val service = instance ?: return false
            if (!FeatureToggleStore(service).isEnabled(FeatureToggleStore.Feature.SCREEN_VISION)) return false
            val externalWindow = service.windows.firstOrNull { it.id == service.lastExternalWindowId }
                ?: service.windows.firstOrNull { window ->
                    try { window.root?.packageName?.toString() != service.packageName } catch (_: Exception) { false }
                }
            val root = externalWindow?.root ?: service.rootInActiveWindow ?: return false
            if (root.packageName?.toString() == service.packageName) {
                try { root.recycle() } catch (_: Exception) { }
                return false
            }
            try {
                val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
                try {
                    if (!target.isEditable || target.isPassword) return false
                    val args = android.os.Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                } finally {
                    try { target.recycle() } catch (_: Exception) { }
                }
            } catch (_: Exception) {
                return false
            } finally {
                try { root.recycle() } catch (_: Exception) { }
            }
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
