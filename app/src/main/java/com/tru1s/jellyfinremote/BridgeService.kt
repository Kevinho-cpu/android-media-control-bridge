package com.tru1s.jellyfinremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.IBinder
import androidx.core.app.NotificationCompat
import android.content.ComponentName
import android.util.Log
import android.media.MediaMetadata
import android.media.session.PlaybackState
class BridgeService : Service() {

    private var server: TinyHttpServer? = null
    private var currentPort: Int = 8765

    override fun onCreate() {
        super.onCreate()
        ensureNotifChannel()
        // Important: DO NOT call startForeground() here on Android 12+/target 34
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // It is now legal to enter foreground
        startForeground(1, buildNotif("Starting…"))
        startServerSafely()
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        server?.stop()
        server = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun sessionsJson(): String {
        val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val cn = ComponentName(this, NotifAccess::class.java)
        val controllers: List<MediaController> = try {
            msm.getActiveSessions(cn)
        } catch (_: SecurityException) {
            emptyList()
        }

        fun esc(s: String?): String = (s ?: "").replace("\\", "\\\\").replace("\"", "\\\"")

        val items = controllers.map { c ->
            val st = c.playbackState?.state ?: -1
            val stateStr = when (st) {
                PlaybackState.STATE_PLAYING -> "PLAYING"
                PlaybackState.STATE_PAUSED -> "PAUSED"
                PlaybackState.STATE_STOPPED -> "STOPPED"
                PlaybackState.STATE_BUFFERING -> "BUFFERING"
                else -> "UNKNOWN"
            }
            val title = c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            val artist = c.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            """{"package":"${esc(c.packageName)}","state":"$stateStr","title":"${esc(title)}","artist":"${esc(artist)}"}"""
        }

        return "[${items.joinToString(",")}]"
    }
    private fun ensureNotifChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("jfbridge", "JF Bridge", NotificationManager.IMPORTANCE_MIN)
        )
    }

    private fun buildNotif(text: String): Notification =
        NotificationCompat.Builder(this, "jfbridge")
            .setContentTitle("JF Bridge running")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .build()

    private fun startServerSafely() {
        val pref = getSharedPreferences("bridge", Context.MODE_PRIVATE)
        currentPort = pref.getInt("port", 8765)
        val secret = pref.getString("secret", "changeme") ?: "changeme"

        server?.stop()
        server = TinyHttpServer(
            currentPort,
            secret,
            handler = { cmd, argMs -> handleCmd(cmd, argMs) },
            sessionsProvider = { sessionsJson() } // <-- NEW
        ).also { it.start() }

        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(1, buildNotif("HTTP on :$currentPort"))
        } catch (_: SecurityException) {
            // On Android 13+ if notifications are restricted, don't crash.
        }
    }

    private fun handleCmd(cmd: String, argMs: Long?): Boolean {
        val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager

        // Use our NotificationListener's ComponentName so Android returns sessions for this listener
        val cn = ComponentName(this, NotifAccess::class.java)

        val controllers: List<MediaController> = try {
            msm.getActiveSessions(cn)
        } catch (_: SecurityException) {
            emptyList() // Notification access not granted yet
        }

        if (controllers.isEmpty()) {
            Log.w("JFBridge", "No active media sessions. NotifAccess enabled=${NotifAccess.isEnabled(this)}")
            return false
        }

        // Prefer a controller that is actually playing/paused (has playbackState)
        val controller = controllers.firstOrNull { it.playbackState != null } ?: controllers.first()
        val tc = controller.transportControls

        when (cmd) {
            "play" -> tc.play()
            "pause" -> tc.pause()
            "toggle" -> {
                val st = controller.playbackState
                if (st != null && st.state == android.media.session.PlaybackState.STATE_PLAYING) tc.pause() else tc.play()
            }
            "next" -> tc.skipToNext()
            "prev" -> tc.skipToPrevious()
            "seek" -> tc.seekTo(argMs ?: 0L)
            "volup" -> (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager)
                .adjustVolume(android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI)
            "voldown" -> (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager)
                .adjustVolume(android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI)
            else -> return false
        }
        return true
    }
}
