package com.chtai.assistant

import android.app.*
import android.content.Context
import android.content.Intent
import android.provider.ContactsContract
import android.net.Uri
import android.telephony.SmsManager
import android.telecom.TelecomManager
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/** Local-only wake listener. Uses short overlapping windows and voice-activity gating. */
// Build includes the SIM permission and wake full-screen behavior.
// Rebuild after correcting SIM-slot phrase normalization.
class WakeWordService : Service() {
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private val channelId = "cht_wake_service_v2"
    private val notificationId = 7701
    private val wakeNotificationId = 7704
    private val answerNotificationId = 7705
    private val backgroundLocalAi = LocalAiEngine()
    private val backgroundLocalAiLoaded = AtomicBoolean(false)

    // The Activity and the foreground service share this private log. Service failures
    // were previously visible only in the notification, so diagnostics falsely said "No errors".
    private fun logWakeEvent(message: String, error: Throwable? = null) {
        try {
            val file = File(filesDir, "jarvis_diagnostics.log")
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date())
            val details = if (error == null) "" else "\\n" +
                android.util.Log.getStackTraceString(error).take(12000)
            synchronized(WAKE_LOG_LOCK) {
                file.appendText("\\n[" + stamp + "] wake_service: " + message +
                    (error?.let { " / " + it.javaClass.simpleName + ": " + it.message } ?: "") +
                    details + "\\n")
                if (file.length() > 512000L) file.writeText(file.readText().takeLast(256000))
            }
        } catch (_: Exception) {}
    }

    override fun onCreate() {
        super.onCreate()
        logWakeEvent("service created")
        createChannel()
        startForeground(notificationId, buildNotification("در حال آماده‌سازی تشخیص آفلاین فارسی"))
        try {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "CHTAI:WakeWord")
            wakeLock?.setReferenceCounted(false)
            wakeLock?.acquire()
        } catch (_: Exception) {}
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(channelId, "گوش‌به‌زنگ JARVIS", NotificationManager.IMPORTANCE_HIGH)
                .apply { lockscreenVisibility = Notification.VISIBILITY_PUBLIC }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String, wakeDetected: Boolean = false): Notification {
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            if (wakeDetected) putExtra(MainActivity.EXTRA_WAKE_DETECTED, true)
        }
        val content = PendingIntent.getActivity(this, 7702, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = Intent(this, WakeWordService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(this, 7703, stop,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(if (wakeDetected) "JARVIS صدایت را شنید" else "JARVIS فعال است")
            .setContentText(message)
            .setContentIntent(content)
            .setFullScreenIntent(if (wakeDetected) content else null, wakeDetected)
            .setOngoing(!wakeDetected)
            .setAutoCancel(wakeDetected)
            .setOnlyAlertOnce(!wakeDetected)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(if (wakeDetected) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_LOW)
            // On supported lock screens this brings the command screen forward.
            .addAction(android.R.drawable.ic_media_pause, "توقف گوش‌به‌زنگ", stopPending)
            .build()
    }

    private fun updateNotification(message: String, wakeDetected: Boolean = false) {
        val manager = getSystemService(NotificationManager::class.java)
        if (wakeDetected) {
            // Post a separate alert so Android treats the full-screen wake intent as a new alert.
            manager.notify(wakeNotificationId, buildNotification(message, true))
        } else {
            manager.notify(notificationId, buildNotification(message))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            logWakeEvent("stop requested by user")
            running.set(false)
            stopSelf()
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).cancel(wakeNotificationId)
        if (running.compareAndSet(false, true)) {
            logWakeEvent("worker starting")
            worker = Thread {
                var failures = 0
                // Keep recovering from transient microphone/Whisper failures for as long
                // as the user has left standby enabled; do not silently give up after 5 retries.
                while (running.get()) {
                    localWakeLoop()
                    if (!running.get()) break
                    failures++
                    val delayMs = (1500L * failures).coerceAtMost(15000L)
                    logWakeEvent("wake loop ended unexpectedly; retry " + failures + " after " + delayMs + " ms")
                    updateNotification("گوش‌به‌زنگ موقتاً قطع شد؛ بازیابی خودکار شماره " + failures)
                    try { Thread.sleep(delayMs) }
                    catch (_: InterruptedException) { break }
                }
                logWakeEvent("wake worker loop exited")
            }.also {
                it.name = "Jarvis-Local-Wake"
                it.start()
            }
        }
        return START_STICKY
    }

    private fun localWakeLoop() {
        val model = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(filesDir, "models"), "ggml-base.bin")
        if (!model.isFile || model.length() < 15_000_000L) {
            logWakeEvent("Whisper model missing or too small: " + model.absolutePath +
                " / bytes=" + (if (model.exists()) model.length() else 0L))
            updateNotification("برای گوش‌به‌زنگ آفلاین، ابتدا مدل Whisper را در JARVIS دانلود کن")
            running.set(false)
            stopSelf()
            return
        }

        val engine = WhisperEngine()
        var recorder: AudioRecord? = null
        try {
            logWakeEvent("loading Whisper model: " + model.length() + " bytes")
            engine.load(model.absolutePath)
            logWakeEvent("Whisper model loaded")
            val rate = 16000
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT)
            check(min > 0) { "میکروفون ۱۶ کیلوهرتز در دسترس نیست." }
            recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, 12800))
            check(recorder.state == AudioRecord.STATE_INITIALIZED) { "میکروفون آماده نشد." }
            recorder.startRecording()
            logWakeEvent("AudioRecord started; standby listening")
            updateNotification("گوش‌به‌زنگ سریع آفلاین فعال است؛ بگو جارویس")

            val readBuffer = ShortArray(3200)
            var waitingForCommandUntil = 0L
            updateNotification("گوش‌به‌زنگ فعال است؛ بگو " + configuredWakePhrase())

            while (running.get()) {
                val utterance = captureUtterance(recorder, rate, readBuffer) ?: continue
                val heard = normalizeSpeech(engine.transcribe(utterance))
                if (heard.isBlank()) continue

                val wakePhrase = configuredWakePhrase()
                val wakeIndex = heard.indexOf(wakePhrase)
                val hasWake = wakeIndex >= 0 || heard.contains("جارویس") || heard.contains("jarvis") || heard.contains("بیدار شو")
                val command = if (hasWake) {
                    when {
                        wakeIndex >= 0 -> heard.substring(wakeIndex + wakePhrase.length).trim()
                        heard.contains("جارویس") -> heard.substringAfter("جارویس").trim()
                        heard.contains("jarvis") -> heard.substringAfter("jarvis").trim()
                        else -> heard.substringAfter("بیدار شو").trim()
                    }
                } else ""

                if (hasWake && command.length < 2) {
                    logWakeEvent("wake phrase detected: " + heard)
                    // Hand control back to the main conversation UI. The previous code
                    // only spoke from the background service and never notified MainActivity,
                    // so the wake phrase could not actually open live command listening.
                    val appVisible = getSharedPreferences("cht_ai", Context.MODE_PRIVATE)
                        .getBoolean("jarvis_activity_visible", false)
                    running.set(false)
                    if (appVisible) {
                        sendBroadcast(Intent(ACTION_WAKE_DETECTED).setPackage(packageName))
                    } else {
                        updateNotification("جارویس بیدار شد؛ برای گفتن فرمان وارد شو", true)
                    }
                    stopSelf()
                    return
                }

                val actualCommand = when {
                    hasWake && command.length >= 2 -> command
                    !hasWake && System.currentTimeMillis() <= waitingForCommandUntil -> heard
                    else -> continue
                }

                waitingForCommandUntil = 0L
                val actionResult = executeBackgroundPhoneAction(actualCommand)
                val deviceResult = if (actionResult == null) executeBackgroundDeviceAction(actualCommand) else null
                val navigationResult = if (actionResult == null && deviceResult == null) executeBackgroundNavigation(actualCommand) else null
                val answer = actionResult ?: deviceResult ?: navigationResult ?: answerInBackground(actualCommand)
                showAnswerNotification(answer)
                speakWithMicPaused(recorder, answer.take(500))
                updateNotification("گوش‌به‌زنگ فعال است؛ بگو " + configuredWakePhrase())
            }
        } catch (e: Exception) {
            // Persist the actual exception so the diagnostic report can identify why wake failed.
            logWakeEvent("wake loop exception", e)
            updateNotification("خطای موقت تشخیص صدا: " + (e.message ?: "میکروفون") + "؛ تلاش برای بازیابی")
        } finally {
            try { recorder?.stop() } catch (_: Exception) {}
            try { recorder?.release() } catch (_: Exception) {}
            try { engine.unload() } catch (_: Exception) {}
            // Keep the on-device chat model loaded across wake-loop retries for immediate fallback.
        }
    }

    /** Captures one complete utterance using VAD; Whisper runs once per utterance, not every half-second. */
    private fun captureUtterance(recorder: AudioRecord, rate: Int, buffer: ShortArray): FloatArray? {
        val samples = ArrayList<Short>(rate * 4)
        var started = false
        var quietChunks = 0
        var speechChunks = 0
        var elapsedChunks = 0
        var speechEnergy = 0.0
        val maxChunks = 40 // At most 8 seconds; do not keep collecting room audio.
        while (running.get() && elapsedChunks < maxChunks) {
            val n = recorder.read(buffer, 0, buffer.size)
            if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE ||
                n == AudioRecord.ERROR_DEAD_OBJECT) throw IllegalStateException("میکروفون قطع شد.")
            if (n <= 0) continue
            elapsedChunks++
            var energy = 0.0
            for (i in 0 until n) {
                val value = buffer[i].toDouble()
                energy += value * value
            }
            val rms = sqrt(energy / n) / 32768.0
            // A firmer gate plus multiple active chunks rejects brief clicks and low room noise.
            if (rms >= 0.0045) {
                started = true
                quietChunks = 0
                speechChunks++
                speechEnergy += rms
            } else if (started) {
                quietChunks++
            }
            if (started) for (i in 0 until n) samples.add(buffer[i])
            if (started && quietChunks >= 4) break
        }
        // Require at least ~600 ms of actual voice activity before sending audio to Whisper.
        if (!started || speechChunks < 3 || speechEnergy / speechChunks < 0.0045 ||
            samples.size < rate * 3 / 5) return null
        return FloatArray(samples.size) { samples[it].toFloat() / 32768f }
    }

    private fun configuredWakePhrase(): String {
        val raw = getSharedPreferences("cht_ai", Context.MODE_PRIVATE)
            .getString("wake_phrase", "جارویس") ?: "جارویس"
        return normalizeSpeech(raw).ifBlank { "جارویس" }
    }



    /** Executes deterministic phone controls in standby instead of replying with text only. */
    private fun executeBackgroundDeviceAction(command: String): String? {
        val q = normalizeSpeech(command)
            .replace(Regex("""\\s+"""), " ").trim()
        if (q.contains("چراغ") || q.contains("فلش") || q.contains("فلاش")) {
            val enable = !q.contains("خاموش")
            return try {
                val camera = getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                val cameraId = camera.cameraIdList.firstOrNull { id ->
                    camera.getCameraCharacteristics(id).get(
                        android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE
                    ) == true
                } ?: return "چراغ‌قوه روی این گوشی پیدا نشد."
                camera.setTorchMode(cameraId, enable)
                if (enable) "چراغ‌قوه روشن شد." else "چراغ‌قوه خاموش شد."
            } catch (e: Exception) {
                "تغییر چراغ‌قوه ممکن نشد؛ مجوز دوربین یا وضعیت فلش را بررسی کن."
            }
        }
        if (q.contains("صدا") || q.contains("ولوم") || q.contains("بلندی")) {
            return try {
                val audio = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                val match = Regex("""([0-9]{1,3})""").find(q)?.value?.toIntOrNull()
                if (match != null) {
                    val max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                    audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                        (max * match.coerceIn(0, 100) / 100.0).toInt(), 0)
                    "صدای رسانه روی $match درصد تنظیم شد."
                } else if (q.contains("کم")) {
                    audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                        android.media.AudioManager.ADJUST_LOWER, 0)
                    "صدای رسانه کم شد."
                } else if (q.contains("زیاد") || q.contains("بیشتر")) {
                    audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                        android.media.AudioManager.ADJUST_RAISE, 0)
                    "صدای رسانه زیاد شد."
                } else return "برای تنظیم صدا، درصد را هم بگو؛ مثلاً صدا را روی ۵۰ درصد بگذار."
            } catch (_: Exception) { "تنظیم صدا انجام نشد." }
        }
        if (q.contains("وای فای") || q.contains("wifi")) {
            return openBackgroundSettings(android.provider.Settings.ACTION_WIFI_SETTINGS, "تنظیمات وای‌فای باز شد.")
        }
        if (q.contains("بلوتوث")) {
            return openBackgroundSettings(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS, "تنظیمات بلوتوث باز شد.")
        }
        if (q.contains("باتری")) {
            return openBackgroundSettings(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS, "تنظیمات باتری باز شد.")
        }
        if (q.contains("تنظیمات")) {
            return openBackgroundSettings(android.provider.Settings.ACTION_SETTINGS, "تنظیمات گوشی باز شد.")
        }
        return null
    }

    private fun openBackgroundSettings(action: String, success: String): String {
        return try {
            startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            success
        } catch (_: Exception) { "باز کردن این تنظیمات ممکن نشد." }
    }

    private fun executeBackgroundNavigation(command: String): String? {
        val q = normalizeSpeech(command).replace(Regex("""\s+"""), " ").trim()
        val weather = q.contains("هواشناسی") || q.contains("آب و هوا") || q.contains("اب و هوا") || q.contains("وضعیت هوا")
        val searchMatch = Regex("""(?:در\s+گوگل\s+)?(?:جستجو کن|جست‌وجو کن|بگرد|سرچ کن)\s*(?:برای|دنبال)?\s*(.*)$""").find(q)
        if (weather || searchMatch != null) {
            val place = Regex("""(?:در|برای|شهر)\s+(.+?)(?:\s+(?:رو|را)?\s*(?:چک کن|بررسی کن))?$""").find(q)?.groupValues?.get(1)?.trim().orEmpty()
            val query = if (weather) {
                if (place.isBlank()) "هواشناسی امروز" else "هواشناسی " + place
            } else searchMatch?.groupValues?.get(1)?.trim().orEmpty()
            if (query.isBlank()) return "عبارت جستجو مشخص نیست."
            return try {
                val url = "https://www.google.com/search?q=" + java.net.URLEncoder.encode(query, "UTF-8")
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "نتایج گوگل برای «" + query + "» باز شد."
            } catch (_: Exception) { "بازکردن جستجوی گوگل ممکن نشد؛ مرورگر را بررسی کن." }
        }

        val appTarget = (Regex("""^(?:لطفا\s+)?(.+?)\s+(?:رو\s+|را\s+)?(?:باز\s*کن|اجرا\s*کن|راه\s*بنداز)$""").find(q)?.groupValues?.get(1)?.trim()
            ?: Regex("""^(?:باز\s*کن|اجرا\s*کن)\s+(.+)$""").find(q)?.groupValues?.get(1)?.trim()
            ?: return null).removePrefix("برنامه ").removePrefix("اپلیکیشن ").trim()
        return try {
            val aliases = mapOf(
                "اینستاگرام" to "com.instagram.android", "اینستا" to "com.instagram.android",
                "instagram" to "com.instagram.android", "واتساپ" to "com.whatsapp",
                "واتس اپ" to "com.whatsapp", "whatsapp" to "com.whatsapp",
                "تلگرام" to "org.telegram.messenger", "telegram" to "org.telegram.messenger",
                "یوتیوب" to "com.google.android.youtube", "youtube" to "com.google.android.youtube",
                "کروم" to "com.android.chrome", "chrome" to "com.android.chrome",
                "جیمیل" to "com.google.android.gm", "gmail" to "com.google.android.gm"
            )
            val aliasPackage = aliases.entries.firstOrNull { appTarget.contains(it.key, ignoreCase = true) }?.value
            if (aliasPackage != null) {
                val aliasIntent = packageManager.getLaunchIntentForPackage(aliasPackage)
                    ?: return "برنامه " + appTarget + " روی گوشی نصب نیست."
                aliasIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(aliasIntent)
                return "برنامه " + appTarget + " باز شد."
            }
            val installed = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            val target = appTarget.replace(Regex("""\s+"""), "")
            val candidates = installed.mapNotNull { info ->
                val label = packageManager.getApplicationLabel(info).toString()
                val normalized = normalizeSpeech(label).replace(Regex("""\s+"""), "")
                val score = when {
                    normalized == target -> 100
                    normalized.startsWith(target) || target.startsWith(normalized) -> 80
                    normalized.contains(target) || target.contains(normalized) -> 60
                    else -> 0
                }
                if (score > 0) Triple(info.packageName, label, score) else null
            }.sortedByDescending { it.third }
            val best = candidates.firstOrNull() ?: return "برنامه «" + appTarget + "» پیدا نشد."
            if (candidates.size > 1 && candidates[0].third == candidates[1].third)
                return "چند برنامه با این نام پیدا شد؛ برای انتخاب دقیق، JARVIS را باز کن."
            val launch = packageManager.getLaunchIntentForPackage(best.first) ?: return "این برنامه قابلیت اجرا از JARVIS را ندارد."
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launch)
            "برنامه " + best.second + " باز شد."
        } catch (_: Exception) { "بازکردن برنامه از حالت آماده‌باش ممکن نشد؛ JARVIS را باز کن و دوباره تلاش کن." }
    }

    private fun executeBackgroundPhoneAction(command: String): String? {
        val q = normalizeSpeech(command).replace(Regex("\\s+"), " ").trim()
        val simSlot = when {
            Regex("""(?:سیم ?کارت|سیم)\s*(?:یک|اول|۱|1)""").containsMatchIn(q) -> 0
            Regex("""(?:سیم ?کارت|سیم)\s*(?:دو|دوم|۲|2)""").containsMatchIn(q) -> 1
            else -> null
        }
        val cleanCommand = q.replace(Regex("""(?:با\s*)?(?:سیم ?کارت|سیم)\s*(?:یک|اول|۱|1|دو|دوم|۲|2)"""), " ")
            .replace(Regex("""\s+"""), " ").trim()
        val smsMatch = Regex("""به\s+(.+?)\s+(?:پیام\s*(?:بده|بفرست|ارسال\s*کن)|پیامک\s*(?:بده|بفرست|ارسال\s*کن)|اس\s*ام\s*اس\s*(?:بده|بفرست|ارسال\s*کن))""").find(cleanCommand)
        val callMatch = Regex("""^(?:لطفا\s+)?(?:به|با)\s+(.+?)\s+(?:زنگ\s+بزن|تماس\s+بگیر|تلفن\s+کن)$""").find(cleanCommand)
        val isSms = smsMatch != null
        val recipient = (smsMatch?.groupValues?.get(1) ?: callMatch?.groupValues?.get(1))?.trim() ?: return null
        val body = if (isSms) Regex("""(?:و\s*)?(?:بنویس|متن(?:ش)?(?:\s+این)?(?:\s+باشه)?|بگو|بفرست)\s*[:：،,-]*\s*(.+)$""")
            .find(cleanCommand)?.groupValues?.get(1)?.trim().orEmpty() else ""
        if (isSms && body.isBlank()) return "متن پیام مشخص نیست؛ بگو: به نام مخاطب پیام بده، بنویس متن پیام."
        val required = if (isSms) android.Manifest.permission.SEND_SMS else android.Manifest.permission.CALL_PHONE
        if (checkSelfPermission(required) != PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            val action = if (isSms) "ارسال پیامک" else "تماس"
            return "برای این کار مجوز مخاطبین و " + action + " لازم است؛ JARVIS را باز کن و مجوزها را فعال کن."
        }
        data class Contact(val name: String, val number: String, val score: Int)
        val contacts = ArrayList<Contact>()
        try {
            val projection = arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER)
            contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, null, null, null)?.use { cursor ->
                val nameCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val target = recipient.replace(Regex("\\s+"), "")
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol).orEmpty()
                    val number = cursor.getString(numberCol).orEmpty()
                    val normalized = normalizeSpeech(name).replace(Regex("\\s+"), "")
                    val score = when {
                        normalized == target -> 100
                        normalized.startsWith(target) || target.startsWith(normalized) -> 80
                        normalized.contains(target) || target.contains(normalized) -> 60
                        else -> 0
                    }
                    if (score > 0 && number.isNotBlank()) contacts.add(Contact(name, number, score))
                }
            }
        } catch (_: Exception) {
            return "خواندن مخاطبین ممکن نشد؛ مجوز مخاطبین را در تنظیمات JARVIS بررسی کن."
        }
        val matches = contacts.sortedByDescending { it.score }.distinctBy { it.number }
        if (matches.isEmpty()) return "مخاطبی با نام " + recipient + " پیدا نکردم."
        if (matches.size > 1 && matches[0].score <= matches[1].score) {
            val names = matches.take(3).joinToString("، ") { it.name }
            return "چند مخاطب با نام مشابه پیدا شد: " + names + ". برای جلوگیری از انتخاب اشتباه، JARVIS را باز کن و مخاطب را انتخاب کن."
        }
        val match = matches.first()
        return try {
            if (!isSms) {
                val call = Intent(Intent.ACTION_CALL, Uri.fromParts("tel", match.number, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (simSlot != null) {
                    val account = phoneAccountForSlot(simSlot)
                        ?: return "سیم‌کارت " + (simSlot + 1) + " برای تماس شناسایی نشد؛ تماس برقرار نشد."
                    call.putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, account)
                }
                startActivity(call)
                "در حال تماس با " + match.name + (simSlot?.let { " با سیم‌کارت " + (it + 1) } ?: "")
            } else {
                val sms = smsManagerForSlot(simSlot)
                val parts = sms.divideMessage(body)
                val batchId = System.currentTimeMillis()
                val callbacks = ArrayList<android.app.PendingIntent>()
                for (index in parts.indices) {
                    val callback = Intent(this, SmsSentReceiver::class.java)
                        .setAction(SmsSentReceiver.ACTION_SMS_SENT)
                        .putExtra(SmsSentReceiver.EXTRA_BATCH_ID, batchId)
                        .putExtra(SmsSentReceiver.EXTRA_RECIPIENT, match.name)
                        .putExtra(SmsSentReceiver.EXTRA_PART_COUNT, parts.size)
                        .putExtra(SmsSentReceiver.EXTRA_PART_INDEX, index)
                    callbacks.add(android.app.PendingIntent.getBroadcast(
                        this, (batchId + index).toInt(), callback,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
                    ))
                }
                if (parts.size <= 1) sms.sendTextMessage(match.number, null, body, callbacks.first(), null)
                else sms.sendMultipartTextMessage(match.number, null, parts, callbacks, null)
                "پیامک به " + match.name + " برای ارسال ثبت شد؛ نتیجه ارسال در اعلان جداگانه نمایش داده می‌شود."
            }
        } catch (e: Exception) {
            "اجرای فرمان برای " + match.name + " ناموفق بود: " + (e.message ?: "خطای گوشی")
        }
    }

    private fun activeSubscriptionId(slot: Int): Int? {
        if (Build.VERSION.SDK_INT < 22 || checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return null
        return try {
            val manager = getSystemService(android.telephony.SubscriptionManager::class.java) ?: return null
            manager.activeSubscriptionInfoList?.firstOrNull { it.simSlotIndex == slot }?.subscriptionId
        } catch (_: Exception) { null }
    }

    private fun smsManagerForSlot(slot: Int?): SmsManager {
        if (slot == null || Build.VERSION.SDK_INT < 22) {
            return if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java) ?: SmsManager.getDefault() else SmsManager.getDefault()
        }
        val subId = activeSubscriptionId(slot) ?: throw IllegalStateException("سیم‌کارت ${slot + 1} فعال یا قابل دسترسی نیست")
        return SmsManager.getSmsManagerForSubscriptionId(subId)
    }

    private fun phoneAccountForSlot(slot: Int): android.telecom.PhoneAccountHandle? {
        if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return null
        val subId = activeSubscriptionId(slot) ?: return null
        return try {
            val telecom = getSystemService(TelecomManager::class.java) ?: return null
            telecom.callCapablePhoneAccounts.firstOrNull { it.id == subId.toString() || it.id.contains(subId.toString()) }
        } catch (_: Exception) { null }
    }

    private fun speakWithMicPaused(recorder: AudioRecord, message: String) {
        try { if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() } catch (_: Exception) {}
        speakInBackground(message)
        try { if (running.get() && recorder.state == AudioRecord.STATE_INITIALIZED) recorder.startRecording() } catch (_: Exception) {}
    }

    /** Uses the phone's installed Persian TTS engine for a short hands-free acknowledgement/answer. */
    private fun speakInBackground(message: String) {
        if (message.isBlank()) return
        val cloud = PersianCloudTts(this)
        if (cloud.isConfigured()) {
            var player: android.media.MediaPlayer? = null
            var audioFile: File? = null
            try {
                audioFile = cloud.synthesize(message)
                val completed = java.util.concurrent.CountDownLatch(1)
                player = android.media.MediaPlayer().apply {
                    setDataSource(audioFile!!.absolutePath)
                    setOnCompletionListener { completed.countDown() }
                    setOnErrorListener { _, _, _ -> completed.countDown(); true }
                    prepare()
                    start()
                }
                completed.await(35, java.util.concurrent.TimeUnit.SECONDS)
                try { player?.stop() } catch (_: Exception) {}
                try { player?.release() } catch (_: Exception) {}
                player = null
                try { audioFile.delete() } catch (_: Exception) {}
                return
            } catch (_: Exception) {
                try { player?.release() } catch (_: Exception) {}
                try { audioFile?.delete() } catch (_: Exception) {}
                // Fall back to the phone's installed TTS engine if cloud speech fails.
            }
        }
        val ready = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        var speaker: android.speech.tts.TextToSpeech? = null
        try {
            speaker = android.speech.tts.TextToSpeech(this) { status ->
                if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                    try {
                        // Never let Android silently speak Persian text with its English default voice.
                        val exactFa = speaker?.setLanguage(java.util.Locale.forLanguageTag("fa-IR"))
                            ?: android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED
                        val faResult = if (exactFa < android.speech.tts.TextToSpeech.LANG_AVAILABLE)
                            speaker?.setLanguage(java.util.Locale("fa"))
                                ?: android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED
                        else exactFa
                        if (faResult < android.speech.tts.TextToSpeech.LANG_AVAILABLE) {
                            updateNotification("صدای فارسی نصب نیست؛ بسته گفتار فارسی گوشی را نصب کن")
                            finished.countDown()
                            return@TextToSpeech
                        }
                        speaker?.setSpeechRate(1.08f)
                        speaker?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                            override fun onStart(id: String?) {}
                            override fun onDone(id: String?) { finished.countDown() }
                            @Deprecated("Deprecated in Java")
                            override fun onError(id: String?) { finished.countDown() }
                        })
                        speaker?.speak(message, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "jarvis_bg_reply")
                    } catch (_: Exception) { finished.countDown() }
                } else finished.countDown()
                ready.countDown()
            }
            ready.await(4, java.util.concurrent.TimeUnit.SECONDS)
            finished.await(8, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Exception) {
        } finally {
            try { speaker?.stop(); speaker?.shutdown() } catch (_: Exception) {}
        }
    }

    private fun normalizeSpeech(value: String): String {
        val normalized = value.lowercase()
            .replace("ي", "ی").replace("ك", "ک")
            .replace('٠','0').replace('١','1').replace('٢','2').replace('٣','3').replace('٤','4')
            .replace('٥','5').replace('٦','6').replace('٧','7').replace('٨','8').replace('٩','9')
            .replace('۰','0').replace('۱','1').replace('۲','2').replace('۳','3').replace('۴','4')
            .replace('۵','5').replace('۶','6').replace('۷','7').replace('۸','8').replace('۹','9')
            .replace("‌", " ").replace(Regex("[\\u064B-\\u065F\\u0670]"), "")
            .replace(Regex("\\s+"), " ").trim()
        val words = listOf("جارویس", "گزارش", "اشکال", "خطا", "تعمیر", "خودکار", "تنظیمات",
            "چراغ", "فلش", "بلوتوث", "تماس", "بگیر", "پیامک", "بفرست", "روشن", "خاموش",
            "باتری", "برنامه", "هواشناسی", "جستجو", "مخاطب", "اینترنت", "آنلاین", "محلی")
        fun oneEdit(a: String, b: String): Boolean {
            if (kotlin.math.abs(a.length - b.length) > 1 || a == b) return false
            var i = 0; var j = 0; var edits = 0
            while (i < a.length && j < b.length) {
                if (a[i] == b[j]) { i++; j++; continue }
                if (++edits > 1) return false
                when {
                    a.length == b.length -> { i++; j++ }
                    a.length > b.length -> i++
                    else -> j++
                }
            }
            if (i < a.length || j < b.length) edits++
            return edits == 1
        }
        return normalized.split(Regex("\\s+")).joinToString(" ") { token ->
            if (token.length < 4 || token in words) token
            else words.singleOrNull { oneEdit(token, it) } ?: token
        }
    }

    private fun ensureBackgroundLocalAiLoaded(): Boolean {
        if (backgroundLocalAiLoaded.get() && backgroundLocalAi.isLoaded()) return true
        synchronized(backgroundLocalAi) {
            if (backgroundLocalAiLoaded.get() && backgroundLocalAi.isLoaded()) return true
            val prefs = getSharedPreferences("cht_ai", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("local_ai_enabled", true)) return false
            val savedPath = prefs.getString("local_model_path", "") ?: ""
            val base = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(filesDir, "models")
            val model = if (savedPath.isNotBlank()) File(savedPath) else File(base, "Qwen_Qwen3-1.7B-Q4_K_M.gguf")
            if (!model.isFile || model.length() !in (100L * 1024L * 1024L)..1_800_000_000L) {
                logWakeEvent("local fallback model missing or outside supported size: " + model.absolutePath)
                return false
            }
            try {
                model.inputStream().use { stream ->
                    val magic = ByteArray(4)
                    check(stream.read(magic) == 4 && String(magic, Charsets.US_ASCII) == "GGUF") {
                        "فایل مدل محلی فرمت GGUF ندارد."
                    }
                }
                logWakeEvent("loading local fallback model: " + model.length() + " bytes")
                updateNotification("اتصال آنلاین قطع شد؛ در حال آماده‌سازی هوش محلی")
                backgroundLocalAi.load(model.absolutePath, 2, 1024)
                backgroundLocalAiLoaded.set(true)
                logWakeEvent("local fallback model loaded")
                return true
            } catch (e: Exception) {
                backgroundLocalAiLoaded.set(false)
                logWakeEvent("local fallback model load failed", e)
                return false
            }
        }
    }

    private fun answerInBackground(command: String): String {
        val agent = JarvisAgentCore(this)
        if (agent.isOnlineConfigured() && getSharedPreferences("cht_ai", Context.MODE_PRIVATE).getBoolean("online_ai_enabled", true)) {
            try {
                return agent.askOnline(
                    "به عنوان JARVIS به این درخواست کاربر کوتاه، دقیق و به فارسی پاسخ بده. " +
                        "برنامه در پس‌زمینه است؛ هیچ ادعایی درباره اجرای عملیات گوشی نکن. درخواست: " + command.take(1800),
                    maxTokens = 180,
                    connectTimeoutMs = 2500,
                    readTimeoutMs = 5000
                ).trim().ifBlank { "پاسخ خالی دریافت شد؛ دوباره تلاش کن." }
            } catch (_: Exception) {
                // Fall back to the downloaded on-device model.
            }
        }

        // Load the installed GGUF model on the service worker when needed, then retain it
        // for subsequent offline requests instead of silently returning an unavailable message.
        if (ensureBackgroundLocalAiLoaded()) {
            try {
                val prompt = agent.buildLocalPrompt(
                    "فقط پاسخ کوتاه و مستقیم به فارسی بده. درخواست: " + command.take(700),
                    org.json.JSONArray()
                )
                return backgroundLocalAi.generate(prompt, 96).replace(Regex("""<think>[\s\S]*?</think>"""), "")
                    .trim().ifBlank { "مدل محلی پاسخ خالی داد؛ دوباره بگو." }
            } catch (e: Exception) {
                logWakeEvent("local fallback generation failed", e)
                return "پاسخ محلی آماده نشد: " + (e.message ?: "خطای مدل")
            }
        }
        return "اتصال آنلاین پاسخ نداد و مدل محلی هم بارگذاری نشد. گزارش خطای مدل محلی ثبت شد؛ وجود فایل GGUF و فعال بودن هوش محلی را بررسی کن."
    }

    private fun showAnswerNotification(message: String, title: String = "پاسخ جارویس") {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            updateNotification("مجوز اعلان‌ها خاموش است؛ پاسخ جارویس نمایش داده نمی‌شود")
            return
        }
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(ANSWER_CHANNEL_ID) == null) {
            manager.createNotificationChannel(NotificationChannel(
                ANSWER_CHANNEL_ID, "پاسخ‌های پس‌زمینه JARVIS", NotificationManager.IMPORTANCE_HIGH
            ).apply { lockscreenVisibility = Notification.VISIBILITY_PUBLIC })
        }
        val notification = NotificationCompat.Builder(this, ANSWER_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(message.take(180))
            .setStyle(NotificationCompat.BigTextStyle().bigText(message.take(2500)))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .build()
        manager.notify(answerNotificationId, notification)
    }

    companion object {
        const val ACTION_STOP = "com.chtai.assistant.STOP_WAKE"
        const val ACTION_WAKE_DETECTED = "com.chtai.assistant.WAKE_DETECTED"
        private const val ANSWER_CHANNEL_ID = "jarvis_background_answers"
        private val WAKE_LOG_LOCK = Any()
    }

    override fun onDestroy() {
        running.set(false)
        try { worker?.interrupt() } catch (_: Exception) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        try { backgroundLocalAi.unload(); backgroundLocalAiLoaded.set(false) } catch (e: Exception) {
            logWakeEvent("local model release failed", e)
        }
        logWakeEvent("service destroyed")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

}
