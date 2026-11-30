package com.chtai.assistant

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentUris
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat

class MusicPlaybackService : Service() {
    private data class Track(val id: Long, val title: String)
    private val tracks = mutableListOf<Track>()
    private var player: MediaPlayer? = null
    private var index = -1
    private var paused = false
    private val channel = "jarvis_music_playback"
    private val notificationId = 7812

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "پخش موسیقی JARVIS", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopMusic()
            return START_NOT_STICKY
        }
        // Android requires a foreground service to publish its notification immediately,
        // including when a media-control action arrives before a player exists.
        startForeground(notificationId, makeNotification("در حال آماده‌سازی پخش موسیقی", false))
        when (action) {
            ACTION_PLAY_RANDOM -> loadAndPlay()
            ACTION_NEXT -> move(1)
            ACTION_PREVIOUS -> move(-1)
            ACTION_PAUSE -> pauseMusic()
            ACTION_RESUME -> resumeMusic()
            else -> if (player == null) loadAndPlay()
        }
        return START_NOT_STICKY
    }

    private fun loadAndPlay() {
        try {
            tracks.clear()
            val columns = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.DISPLAY_NAME)
            contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, columns,
                null, null, MediaStore.Audio.Media.DATE_ADDED + " DESC")?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                while (c.moveToNext() && tracks.size < 1000) {
                    val title = c.getString(titleCol)?.takeIf { it.isNotBlank() }
                        ?: c.getString(nameCol)?.takeIf { it.isNotBlank() } ?: "آهنگ"
                    tracks.add(Track(c.getLong(idCol), title))
                }
            }
            if (tracks.isEmpty()) {
                updateNotification("هیچ آهنگی در حافظه پیدا نشد", false)
                stopSelf()
                return
            }
            index = kotlin.random.Random.nextInt(tracks.size)
            playCurrent()
        } catch (_: SecurityException) {
            updateNotification("مجوز دسترسی به فایل‌های موسیقی لازم است", false)
            stopSelf()
        } catch (_: Exception) {
            updateNotification("خواندن فهرست آهنگ‌ها ناموفق بود", false)
            stopSelf()
        }
    }

    private fun move(delta: Int) {
        if (tracks.isEmpty()) { loadAndPlay(); return }
        index = (index + delta + tracks.size) % tracks.size
        playCurrent()
    }

    private fun playCurrent() {
        if (index !in tracks.indices) return
        releasePlayer()
        val track = tracks[index]
        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, track.id)
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                setWakeMode(applicationContext, android.os.PowerManager.PARTIAL_WAKE_LOCK)
                setDataSource(applicationContext, uri)
                setOnPreparedListener {
                    it.start()
                    paused = false
                    updateNotification(track.title, true)
                }
                setOnCompletionListener { move(1) }
                setOnErrorListener { _, _, _ -> move(1); true }
                prepareAsync()
            }
            updateNotification("در حال آماده‌سازی: " + track.title, false)
        } catch (_: Exception) { move(1) }
    }

    private fun pauseMusic() {
        val p = player
        if (p != null && p.isPlaying) {
            p.pause()
            paused = true
            updateNotification(tracks.getOrNull(index)?.title ?: "مکث", false)
        }
    }

    private fun resumeMusic() {
        val p = player
        if (p != null && paused) {
            p.start()
            paused = false
            updateNotification(tracks.getOrNull(index)?.title ?: "در حال پخش", true)
        } else if (p == null) loadAndPlay()
    }

    private fun stopMusic() {
        releasePlayer()
        updateIslandStatus("متوقف", false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releasePlayer() {
        try { player?.setOnCompletionListener(null); player?.setOnErrorListener(null); player?.stop() } catch (_: Exception) { }
        try { player?.release() } catch (_: Exception) { }
        player = null
        paused = false
    }

    private fun actionIntent(action: String, request: Int): PendingIntent {
        return PendingIntent.getService(this, request, Intent(this, MusicPlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun makeNotification(title: String, playing: Boolean) =
        NotificationCompat.Builder(this, channel)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("JARVIS · پخش موسیقی")
            .setContentText(title)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "قبلی", actionIntent(ACTION_PREVIOUS, 1))
            .addAction(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "مکث" else "ادامه", actionIntent(if (playing) ACTION_PAUSE else ACTION_RESUME, 2))
            .addAction(android.R.drawable.ic_media_next, "بعدی", actionIntent(ACTION_NEXT, 3))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "توقف", actionIntent(ACTION_STOP, 4))
            .build()

    private fun updateNotification(title: String, playing: Boolean) {
        getSystemService(NotificationManager::class.java).notify(notificationId, makeNotification(title, playing))
        updateIslandStatus(title, playing)
    }

    private fun updateIslandStatus(title: String, playing: Boolean) {
        val islandPrefs = getSharedPreferences(DynamicIslandService.PREFS, MODE_PRIVATE)
        if (!islandPrefs.getBoolean(DynamicIslandService.KEY_ENABLED, false)) return
        val update = Intent(this, DynamicIslandService::class.java)
            .setAction(DynamicIslandService.ACTION_UPDATE)
            .putExtra(DynamicIslandService.EXTRA_MESSAGE, "موسیقی: ${title.take(100)}")
            .putExtra(DynamicIslandService.EXTRA_MUSIC_ACTIVE, playing)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(update) else startService(update)
        } catch (_: Exception) { }
    }

    override fun onDestroy() { releasePlayer(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_PLAY_RANDOM = "com.chtai.assistant.music.PLAY_RANDOM"
        const val ACTION_NEXT = "com.chtai.assistant.music.NEXT"
        const val ACTION_PREVIOUS = "com.chtai.assistant.music.PREVIOUS"
        const val ACTION_PAUSE = "com.chtai.assistant.music.PAUSE"
        const val ACTION_RESUME = "com.chtai.assistant.music.RESUME"
        const val ACTION_STOP = "com.chtai.assistant.music.STOP"
    }
}
