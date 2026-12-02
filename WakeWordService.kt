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
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            running.set(false)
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
        if (destroyed || !running.compareAndSet(false, true)) return
        worker = Thread({
            localWakeLoop()
        }, "Jarvis-Local-Wake").also { it.start() }
    }

    private fun rmsOf(buf: ShortArray, n: Int): Double {
        if (n <= 0) return 0.0
        var sum = 0.0
        for (k in 0 until n) { val v = buf[k].toDouble(); sum += v * v }
        return Math.sqrt(sum / n)
    }

    private fun normText(x: String) = x.lowercase().replace("ي", "ی").replace("ك", "ک")

    /** Records one spoken command after the wake phrase (stops after ~1s of silence). */
    private fun captureCommand(recorder: AudioRecord, rate: Int): FloatArray? {
        val frame = ShortArray(rate / 10)                       // 100 ms
        val pre = ArrayList<Short>()
        val all = ArrayList<Short>()
        var floor = 0.0; var floorN = 0
        var speaking = false; var silentFrames = 0
        val startedAt = System.currentTimeMillis()
        while (running.get() && System.currentTimeMillis() - startedAt < 9000L) {
            val n = recorder.read(frame, 0, frame.size)
            if (n <= 0) continue
            val r = rmsOf(frame, n)
            if (floorN < 3) { floor = (floor * floorN + r) / (floorN + 1); floorN++ }
            val isSpeech = r > maxOf(floor * 2.5, 700.0)
            if (!speaking) {
                for (k in 0 until n) pre.add(frame[k]); while (pre.size > rate / 3) pre.removeAt(0)
                if (isSpeech && floorN >= 3) { speaking = true; all.addAll(pre) }
                else if (System.currentTimeMillis() - startedAt > 4500L) return null   // nobody spoke
            } else {
                for (k in 0 until n) all.add(frame[k])
                silentFrames = if (isSpeech) 0 else silentFrames + 1
                if (silentFrames >= 10) break                    // 1 s of silence = end of command
            }
        }
        if (all.size < rate / 2) return null
        return FloatArray(all.size) { all[it] / 32768f }
    }

    private fun handOff(command: String) {
        val sp = getSharedPreferences("cht_ai", Context.MODE_PRIVATE)
        if (sp.getBoolean("activity_visible", false)) {
            sendBroadcast(Intent(ACTION_WAKE_DETECTED).setPackage(packageName).putExtra(EXTRA_WAKE_COMMAND, command))
            return
        }
        val launch = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_WAKE_DETECTED, true)
            if (command.isNotBlank()) putExtra(EXTRA_WAKE_COMMAND, command)
        }
        var started = false
        // With "display over other apps" granted, Android allows starting the UI from the background service.
        try {
            if (android.provider.Settings.canDrawOverlays(this)) { startActivity(launch); started = true }
        } catch (_: Exception) { }
        if (!started) {
            // Fallback: tappable notification that carries the already-recognised command.
            val pi = PendingIntent.getActivity(this, 7710 + (System.currentTimeMillis() % 1000).toInt(), launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(this, channelId)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("JARVIS: " + if (command.isBlank()) "صدایت را شنید" else command)
                .setContentText("برای اجرا لمس کن")
                .setContentIntent(pi).setAutoCancel(true)
                .setFullScreenIntent(pi, true)
                .build()
            getSystemService(NotificationManager::class.java).notify(7711, n)
        }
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
            updateNotification("گوش‌به‌زنگ آفلاین فعال است؛ بگو جارویس یا بیدار شو")
            val sp = getSharedPreferences("cht_ai", Context.MODE_PRIVATE)
            val block = ShortArray(rate)
            var prev = ShortArray(rate)
            var noiseFloor = 300.0
            while (running.get() && !Thread.currentThread().isInterrupted) {
                var offset = 0
                val blockStartMs = System.currentTimeMillis()
                while (offset < block.size && running.get() && !Thread.currentThread().isInterrupted) {
                    val count = recorder.read(block, offset, block.size - offset)
                    if (count > 0) offset += count
                    else if (!running.get() || Thread.currentThread().isInterrupted) break
                    else throw IllegalStateException("AudioRecord.read failed: $count")
                }
                if (!running.get() || Thread.currentThread().isInterrupted) break
                if (offset == 0) continue
                val echoBusy = sp.getBoolean("tts_playback_active", false) ||
                    sp.getLong("tts_last_end_ms", 0L) > blockStartMs - 900L
                val window = ShortArray(prev.size + offset)
                System.arraycopy(prev, 0, window, 0, prev.size)
                System.arraycopy(block, 0, window, prev.size, offset)
                prev = block.copyOf(offset)
                if (echoBusy) { prev = ShortArray(rate); continue }
                val level = rmsOf(block, offset)
                if (level < noiseFloor) noiseFloor = noiseFloor * 0.9 + level * 0.1
                else noiseFloor = noiseFloor * 0.995 + level * 0.005
                if (level < maxOf(noiseFloor * 1.8, 450.0) &&
                    rmsOf(window, window.size) < maxOf(noiseFloor * 1.8, 450.0)) continue
                val samples = FloatArray(window.size) { window[it].toFloat() / 32768f }
                val heardRaw = normText(engine.transcribe(samples))
                val heard = heardRaw.replace(" ", "")
                val custom = normText(sp.getString("wake_phrase", "").orEmpty()).replace(" ", "")
                val wakePhrases = listOf("جارویس", "جاروس", "جارویز", "هیجارویس", "بیدارشو", "بیدار", "jarvis") +
                    (if (custom.length >= 3) listOf(custom) else emptyList())
                if (wakePhrases.none { heard.contains(it) }) continue
                updateNotification("جارویس بیدار شد؛ در حال شنیدن فرمان…", wakeDetected = true)
                val tail = heardRaw
                    .replace(Regex("(هی\\s*)?(جارویس|جاروس|جارویز|jarvis)|بیدار\\s*شو"), " ")
                    .replace(custom.ifBlank { "§§" }, " ")
                    .replace(Regex("[،,.؟?!؛:]"), " ").replace(Regex("\\s+"), " ").trim()
                var command = if (tail.length >= 3) tail else ""
                if (command.isBlank()) {
                    try {
                        val tone = android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 70)
                        tone.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 120)
                        Thread.sleep(320)
                        tone.release()
                    } catch (_: Exception) { }
                    val clip = captureCommand(recorder, rate)
                    if (clip != null) command = normText(engine.transcribe(clip))
                        .replace(Regex("(هی\\s*)?(جارویس|جاروس|جارویز|jarvis)"), " ")
                        .replace(Regex("\\s+"), " ").trim()
                }
                handOff(command)
                try { recorder.stop() } catch (_: Exception) { }
                val resumeAt = System.currentTimeMillis() + 7000L
                while (running.get() && !Thread.currentThread().isInterrupted &&
                    (System.currentTimeMillis() < resumeAt || sp.getBoolean("tts_playback_active", false))) {
                    try { Thread.sleep(250) } catch (_: InterruptedException) { break }
                }
                if (!running.get()) break
                recorder.startRecording()
                prev = ShortArray(rate)
                updateNotification("گوش‌به‌زنگ آفلاین فعال است؛ بگو جارویس یا بیدار شو")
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
        const val EXTRA_WAKE_COMMAND = "com.chtai.assistant.EXTRA_WAKE_COMMAND"
    }
}
