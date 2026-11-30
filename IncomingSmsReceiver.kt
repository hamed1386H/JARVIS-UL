package com.chtai.assistant

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SmsMessage
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Optional AI-assisted SMS auto-reply. It is inactive unless the user enables both
 * auto-SMS and auto-reply in JARVIS and grants RECEIVE_SMS and SEND_SMS.
 */
class IncomingSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != "android.provider.Telephony.SMS_RECEIVED") return
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("cht_ai", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("auto_sms_enabled", false) ||
            !prefs.getBoolean("auto_reply_enabled", false) ||
            !prefs.getBoolean("online_ai_enabled", true) ||
            app.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED ||
            app.checkSelfPermission(android.Manifest.permission.SEND_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return

        val extras = intent.extras ?: return
        val pdus = extras.get("pdus") as? Array<*> ?: return
        val format = extras.getString("format")
        val messages = pdus.mapNotNull { pdu ->
            try {
                val bytes = pdu as? ByteArray ?: return@mapNotNull null
                if (Build.VERSION.SDK_INT >= 23) SmsMessage.createFromPdu(bytes, format)
                else SmsMessage.createFromPdu(bytes)
            } catch (_: Exception) { null }
        }
        if (messages.isEmpty()) return
        val sender = messages.first().originatingAddress?.trim().orEmpty()
        val body = messages.joinToString("") { it.messageBody.orEmpty() }.trim()
        if (!sender.matches(Regex("^\\+?[0-9]{8,15}$")) || body.length < 2 || body.length > 3000) return
        // Never auto-reply to OTPs, verification codes, or obvious financial security messages.
        val sensitive = Regex("(?i)(otp|رمز\\s*(پویا|یکبار|عبور|تایید|تأیید)|کد\\s*(تایید|تأیید|ورود|امنیتی)|verification\\s*code|one.?time\\s*password|رمز بانکی)")
        if (sensitive.containsMatchIn(body) || Regex("\\b[0-9]{4,8}\\b").containsMatchIn(body)) return

        val senderKey = MessageDigest.getInstance("SHA-256")
            .digest(sender.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val stampKey = "auto_reply_last_$senderKey"
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(stampKey, 0L) < 5 * 60 * 1000L) return
        prefs.edit().putLong(stampKey, now).apply()

        val pending = goAsync()
        worker.execute {
            try {
                val agent = JarvisAgentCore(app)
                if (!agent.isOnlineConfigured()) return@execute
                val prompt = "به این پیامک دریافتی یک پاسخ کوتاه و طبیعی فارسی بده. حداکثر ۲ جمله و ۲۵۰ نویسه. " +
                    "هیچ تعهد، پرداخت، تأیید هویت، افشای اطلاعات خصوصی یا اقدام بیرونی را قبول نکن. " +
                    "اگر پیام مبهم یا مشکوک است، فقط بگو بعداً پاسخ می‌دهم. متن پیامک: " + body.take(1800)
                val answer = agent.askOnline(prompt, maxInputChars = 2200, maxOutputChars = 700, connectTimeoutMs = 3000, readTimeoutMs = 5000)
                    .replace(Regex("<think>[\\s\\S]*?</think>"), "")
                    .replace(Regex("[\\r\\n]+"), " ")
                    .trim().take(250)
                if (answer.isNotBlank() &&
                    prefs.getBoolean("auto_sms_enabled", false) &&
                    prefs.getBoolean("auto_reply_enabled", false) &&
                    prefs.getBoolean("online_ai_enabled", true)) {
                    SmsManager.getDefault().sendTextMessage(sender, null, answer, null, null)
                }
            } catch (_: Exception) {
                // A failed AI/network response must not trigger a guessed or generic message.
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor()
    }
}
