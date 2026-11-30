package com.chtai.assistant

import android.app.*
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local-only wake listener.
 *
 * The service owns the microphone while standby is enabled. On detecting the wake phrase
 * it releases AudioRecord and posts a notification which the user can tap to open JARVIS.
 * This avoids trying to launch an Activity or a microphone recognizer from the background,
 * both of which are restricted on modern Android versions.
 */
class WakeWordService : Service() {
    private val running = AtomicBoolean(false)
    @Volatile private var worker: Thread? = null
    @Volatile private var activeRecorder: AudioRecord? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var retryCount = 0
    @Volatile private var destroyed = false

    private val channelId = "cht_wake_service"
    private val notificationId = 7701

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(notificationId, buildNotification("در حال آماده‌سازی تشخیص آفلاین فارسی"))
        try {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "CHTAI:WakeWord")
            wakeLock?.setReferenceCounted(false)
            wakeLock?.acquire(10L * 60L * 60L * 1000L)
        } catch (_: Exception) { }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(channelId, "گوش‌به‌زنگ JARVIS", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String, wakeDetected: Boolean = false): Notification {
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (wakeDetected) putExtra(EXTRA_WAKE_DETECTED, true)
        }
        val content = PendingIntent.getActivity(
            this, 7702, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = Intent(this, WakeWordService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 7703, stop, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(if (wakeDetected) "JARVIS صدایت را شنید" else "JARVIS فعال است")
            .setContentText(message)
            .setContentIntent(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply {
                if (wakeDetected) addAction(android.R.drawable.ic_media_play, "بازکردن و فرمان دادن", content)
                addAction(android.R.drawable.ic_media_pause, "توقف گوش‌به‌زنگ", stopPending)
            }
            .build()
    }

    private fun updateNotification(message: String, wakeDetected: Boolean = false) {
        getSystemService(NotificationManager::class.java)
            .notify(notificationId, buildNotification(message, wakeDetected))
        val islandPrefs = getSharedPreferences(DynamicIslandService.PREFS, Context.MODE_PRIVATE)
        if (islandPrefs.getBoolean(DynamicIslandService.KEY_ENABLED, false)) {
            try {
                val update = Intent(this, DynamicIslandService::class.java)
                    .setAction(DynamicIslandService.ACTION_UPDATE)
                    .putExtra(DynamicIslandService.EXTRA_MESSAGE, message)
                    .putExtra(DynamicIslandService.EXTRA_MIC_ACTIVE, running.get() && !wakeDetected)
                ContextCompat.startForegroundService(this, update)
            } catch (_: Exception) { }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            running.set(false)
            updateNotification("گوش‌به‌زنگ خاموش شد")
            try { activeRecorder?.stop() } catch (_: Exception) { }
            try { worker?.interrupt() } catch (_: Exception) { }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startWorkerIfNeeded()
        return START_STICKY
    }

    private fun findWhisperModel(): File? {
        val downloadDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        val candidates = listOfNotNull(
            downloadDir?.let { File(it, "ggml-base.bin") },
            downloadDir?.let { File(it, "ggml-base-persian-q8_0.bin") },
            File(filesDir, "ggml-base.bin"),
            File(filesDir, "ggml-base-persian-q8_0.bin"),
            File(File(filesDir, "models"), "ggml-base.bin"),
            File(File(filesDir, "models"), "ggml-base-persian-q8_0.bin")
        )
        return candidates.firstOrNull { it.isFile && it.length() > 15_000_000L }
    }

    private fun startWorkerIfNeeded() {
        if (!FeatureToggleStore(this).isEnabled(FeatureToggleStore.Feature.VOICE_INPUT)) {
            running.set(false)
            stopSelf()
            return
        }
        if (destroyed || !running.compareAndSet(false, true)) return
        if (wakeLock?.isHeld != true) {
            try { wakeLock?.acquire(10L * 60L * 60L * 1000L) } catch (_: Exception) { }
        }
        worker = Thread({
            localWakeLoop()
        }, "Jarvis-Local-Wake").also { it.start() }
    }

    private fun localWakeLoop() {
        val model = findWhisperModel()
        if (model == null) {
            running.set(false)
            updateNotification("مدل Whisper پیدا نشد؛ JARVIS را باز کن و مدل گفتار را دانلود کن")
            getSharedPreferences("cht_ai", Context.MODE_PRIVATE).edit()
                .putBoolean("wake_mode_enabled", false).apply()
            stopSelf()
            return
        }

        val engine = WhisperEngine()
        var recorder: AudioRecord? = null
        try {
            updateNotification("در حال بارگذاری مدل Whisper آفلاین")
            engine.load(model.absolutePath)

            val rate = 16000
            val min = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            check(min > 0) { "AudioRecord buffer unavailable: $min" }

            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, rate * 2 * 2)
            )
            check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Microphone recorder initialization failed" }
            activeRecorder = recorder
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone did not enter recording state" }

            retryCount = 0
            updateNotification("گوش‌به‌زنگ آفلاین فعال است؛ بگو جارویس")
            val chunk = ShortArray(rate * 2)

            while (running.get() &&
                FeatureToggleStore(this).isEnabled(FeatureToggleStore.Feature.VOICE_INPUT) &&
                !Thread.currentThread().isInterrupted) {
                if (wakeLock?.isHeld != true) {
                    try { wakeLock?.acquire(10L * 60L * 60L * 1000L) } catch (_: Exception) { }
                }
                var offset = 0
                while (offset < chunk.size && running.get() && !Thread.currentThread().isInterrupted) {
                    val count = recorder.read(chunk, offset, chunk.size - offset)
                    if (count > 0) offset += count
                    else if (!running.get() || Thread.currentThread().isInterrupted) break
                    else throw IllegalStateException("AudioRecord.read failed: $count")
                }
                if (!running.get() || Thread.currentThread().isInterrupted) break
                if (offset == 0) continue

                val samples = FloatArray(offset) { chunk[it].toFloat() / 32768f }
                val heard = engine.transcribe(samples).lowercase()
                    .replace("ي", "ی")
                    .replace("ك", "ک")
                    .replace(" ", "")
                val customPhrase = getSharedPreferences("cht_ai", Context.MODE_PRIVATE)
                    .getString("wake_phrase_custom", "").orEmpty()
                    .lowercase()
                    .replace("ي", "ی")
                    .replace("ك", "ک")
                    .replace(Regex("[^\\p{L}\\p{N}]"), "")
                val wakePhrases = listOf(
                    "جارویس", "هیجارویس", "جارویسبیدارشو", "جارویسگوشکن",
                    "بیدارشو", "jarvis"
                ) + listOf(customPhrase).filter { it.length in 3..32 }
                if (wakePhrases.any { heard.contains(it) }) {
                    running.set(false)
                    try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) { }
                    updateNotification("جارویس بیدار شد؛ برای فرمان دادن اعلان را لمس کن", wakeDetected = true)
                    sendBroadcast(Intent(ACTION_WAKE_DETECTED).setPackage(packageName))
                    break
                }
            }
        } catch (error: Exception) {
            if (!destroyed && running.get()) {
                running.set(false)
                updateNotification("خطای گوش‌به‌زنگ؛ تلاش دوباره برای راه‌اندازی")
                retryCount++
                if (retryCount <= 3) {
                    mainHandler.postDelayed({ startWorkerIfNeeded() }, 3000L * retryCount)
                } else {
                    getSharedPreferences("cht_ai", Context.MODE_PRIVATE).edit()
                        .putBoolean("wake_mode_enabled", false).apply()
                    updateNotification("گوش‌به‌زنگ متوقف شد؛ JARVIS را باز و دوباره فعال کن")
                    stopSelf()
                }
            }
        } finally {
            activeRecorder = null
            try { recorder?.stop() } catch (_: Exception) { }
            try { recorder?.release() } catch (_: Exception) { }
            try { engine.unload() } catch (_: Exception) { }
            if (worker === Thread.currentThread()) worker = null
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Do not stop the user-enabled foreground listener when the app task is swiped away.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroyed = true
        running.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        try { activeRecorder?.stop() } catch (_: Exception) { }
        try { worker?.interrupt() } catch (_: Exception) { }
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) { }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_STOP = "com.chtai.assistant.STOP_WAKE"
        const val ACTION_WAKE_DETECTED = "com.chtai.assistant.WAKE_DETECTED"
        const val EXTRA_WAKE_DETECTED = "com.chtai.assistant.EXTRA_WAKE_DETECTED"
    }
}
