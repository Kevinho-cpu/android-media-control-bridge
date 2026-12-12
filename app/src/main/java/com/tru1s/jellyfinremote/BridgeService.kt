package com.tru1s.jellyfinremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.app.SearchManager
import android.content.IntentFilter
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.BatteryManager
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class BridgeService : Service() {

    private var server: TinyHttpServer? = null
    private var currentPort: Int = 8765

    // ---------- Lifecycle ----------

    override fun onCreate() {
        super.onCreate()
        ensureNotifChannel()
        UiBus.postLog(this, "BridgeService created")
        // Do NOT call startForeground() here on Android 12+/target 34
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Enter foreground and bring up the HTTP bridge
        startForeground(1, buildNotif("Starting…"))
        startServerSafely()

        ServiceState.isRunning = true
        val ip = Utils.currentIpAddress(this) ?: "0.0.0.0"
        val endpoint = "http://$ip:$currentPort"
        UiBus.postStatus(this, true, endpoint)
        UiBus.postLog(this, "Service started at $endpoint")

        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        server?.stop()
        server = null
        ServiceState.isRunning = false
        UiBus.postLog(this, "BridgeService destroyed")
        UiBus.postStatus(this, false, null)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------- HTTP: JSON providers ----------

    /** Debug: list active sessions as a JSON array */
    private fun sessionsJson(): String {
        val msm = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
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

    /** JSON for /nowplaying (serializes the map from BridgeIntrospector) */
    private fun nowPlayingJson(): String {
        val map = BridgeIntrospector.snapshotNowPlaying(this)
        return JSONObject(map as Map<*, *>).toString()
    }

    /** Battery snapshot for GET /battery. Uses the sticky ACTION_BATTERY_CHANGED intent. */
    private fun batteryJson(): String {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val level = try { bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } catch (_: Exception) { -1 }
        val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
        return JSONObject()
            .put("level", level)
            .put("scale", scale)
            .put("charging", charging)
            .put("plugged", plugged)
            .toString()
    }

    /** Bytes for /art (JPEG), or null for 404 */
    private fun artBytes(): ByteArray? = BridgeIntrospector.currentArt(this)

    // ---------- Notification / service plumbing ----------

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
            port = currentPort,
            secret = secret,
            handler = ::handleCmd,
            sessionsProvider = { sessionsJson() },
            nowPlayingProvider = { nowPlayingJson() },
            batteryProvider = { batteryJson() },
            artProvider = { artBytes() },
            launcher = ::launchExternal
        ).also { it.start() }

        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(1, buildNotif("HTTP on :$currentPort"))
        } catch (_: SecurityException) {
            // Android 13+ may block notifications; ignore
        }
    }

    // ---------- Media controls ----------

    /**
     * 启动类动作：把 intent 直接发给系统/App，不依赖当前有没有媒体会话。
     *  - url    : ACTION_VIEW（music.apple.com 深链，manifest 已 AutoVerify 绑定到 Apple Music）
     *  - search : MEDIA_PLAY_FROM_SEARCH，指定 Apple Music 包名；失败退回 MEDIA_SEARCH
     *
     * 注意：compileSdk 36 的 android.jar 里已没有 Intent.ACTION_MEDIA_PLAY_FROM_SEARCH /
     * ACTION_MEDIA_SEARCH 这两个常量（编译报 Unresolved reference），改用等值的字面量。
     */
    private fun launchExternal(kind: String, value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty()) return false
        fun fire(intent: Intent): Boolean = try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w("JFBridge", "launch $kind failed: ${e.message}")
            false
        }

        val am = "com.apple.android.music"
        val ok: Boolean = when (kind) {
            "url" -> fire(Intent(Intent.ACTION_VIEW, Uri.parse(v)))
            "psearch" -> {
                // 走 MediaController：Apple Music 收到 playFromSearch 有可能自己搜并播，
                // 比 intent 可靠（实测 ACTION_MEDIA_PLAY_FROM_SEARCH 被 App 忽略）
                val msm = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
                val cn = ComponentName(this, NotifAccess::class.java)
                val controllers = try {
                    msm.getActiveSessions(cn)
                } catch (_: SecurityException) {
                    emptyList()
                }
                val c = SessionPicker.pick(controllers, am)
                if (c == null) {
                    Log.w("JFBridge", "psearch: 没有可用的媒体会话")
                    false
                } else {
                    try {
                        c.transportControls.playFromSearch(v, null)
                        true
                    } catch (e: Exception) {
                        Log.w("JFBridge", "playFromSearch 失败：${e.message}")
                        false
                    }
                }
            }
            else -> {
                var done = false
                for (action in arrayOf(
                    "android.media.action.MEDIA_PLAY_FROM_SEARCH",
                    "android.intent.action.MEDIA_SEARCH"
                )) {
                    val i = Intent(action)
                    i.setPackage(am)
                    i.putExtra(SearchManager.QUERY, v)
                    if (fire(i)) { done = true; break }
                }
                done
            }
        }
        UiBus.postLog(this, if (ok) "Action: $kind -> ${v.take(70)}" else "Action: $kind 启动失败 ${v.take(50)}")
        return ok
    }

    private fun handleCmd(cmd: String, argMs: Long?, pkg: String? = null): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val music = android.media.AudioManager.STREAM_MUSIC

        // Volume commands do NOT depend on an active media session and work with screen off.
        when (cmd) {
            "volume" -> {
                val idx = (argMs ?: 0L).toInt().coerceIn(0, am.getStreamMaxVolume(music))
                am.setStreamVolume(music, idx, 0)
                UiBus.postLog(this, "Action: volume = $idx")
                return true
            }
            "volup", "voldown" -> {
                val cur = am.getStreamVolume(music)
                val max = am.getStreamMaxVolume(music)
                val next = if (cmd == "volup") (cur + 1).coerceAtMost(max) else (cur - 1).coerceAtLeast(0)
                am.setStreamVolume(music, next, 0)
                UiBus.postLog(this, "Action: $cmd $cur -> $next")
                return true
            }
        }

        val msm = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
        val cn = ComponentName(this, NotifAccess::class.java)

        val controllers: List<MediaController> = try {
            msm.getActiveSessions(cn)
        } catch (_: SecurityException) {
            emptyList()
        }

        if (controllers.isEmpty()) {
            Log.w("JFBridge", "No active media sessions. NotifAccess enabled=${NotifAccess.isEnabled(this)}")
            UiBus.postLog(this, "No active media sessions for '$cmd'")
            return false
        }

        val controller = SessionPicker.pick(controllers, pkg)
            ?: run {
                Log.w("JFBridge", "No usable media session for '$cmd' pkg=$pkg")
                UiBus.postLog(this, "No usable session for '$cmd' (pkg=${pkg ?: "auto"})")
                return false
            }
        val tc = controller.transportControls

        when (cmd) {
            "play" -> tc.play()
            "pause" -> tc.pause()
            "toggle" -> {
                val st = controller.playbackState
                if (st != null && st.state == PlaybackState.STATE_PLAYING) tc.pause() else tc.play()
            }
            "next" -> tc.skipToNext()
            "prev" -> tc.skipToPrevious()
            "seek" -> tc.seekTo(argMs ?: 0L)
            else -> return false
        }

        UiBus.postLog(this, "Action: $cmd" + (argMs?.let { " ($it ms)" } ?: ""))
        return true
    }
}

/**
 * Picks which MediaSession to control/inspect.
 *
 * Explicit ?pkg= wins. Otherwise highest score wins:
 *   PLAYING 1000 / BUFFERING 800 / has title +500 / PAUSED 200 / others 50,
 *   ties broken by the most recently updated position.
 * Rationale: stopped players keep a metadata-only session, stale players keep an empty
 * one; scoring avoids sending commands to (or displaying) the wrong/hollow session.
 */
object SessionPicker {
    private fun real(s: String?): Boolean =
        !s.isNullOrBlank() && s != "未知" && !s.equals("unknown", ignoreCase = true)

    private fun score(c: MediaController): Int {
        var s = when (c.playbackState?.state) {
            PlaybackState.STATE_PLAYING -> 1000
            PlaybackState.STATE_BUFFERING -> 800
            PlaybackState.STATE_PAUSED -> 200
            PlaybackState.STATE_STOPPED -> 100
            else -> 50
        }
        val md = c.metadata
        if (real(md?.getString(MediaMetadata.METADATA_KEY_TITLE))) s += 300
        if ((md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L) > 0L) s += 400
        if (real(md?.getString(MediaMetadata.METADATA_KEY_ARTIST))) s += 100
        return s
    }

    fun pick(list: List<MediaController>, pkg: String? = null): MediaController? {
        if (list.isEmpty()) return null
        if (!pkg.isNullOrBlank()) {
            list.firstOrNull { it.packageName == pkg }?.let { return it }
        }
        return list.maxWithOrNull(
            compareBy<MediaController> { score(it) }
                .thenBy { it.playbackState?.lastPositionUpdateTime ?: 0L }
        )
    }
}

/** Reads current media info/art from the phone’s active MediaSession(s). */
object BridgeIntrospector {
    fun snapshotNowPlaying(ctx: Context): Map<String, Any?> {
        val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val comp = ComponentName(ctx, NotifAccess::class.java)
        val controllers = try { msm.getActiveSessions(comp) } catch (_: SecurityException) { emptyList<MediaController>() }

        val mc = SessionPicker.pick(controllers)

        val md = mc?.metadata
        val st = mc?.playbackState
        val posMs = st?.position ?: 0L
        val durMs = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L

        // app label (best-effort)
        val label = try {
            val pm = ctx.packageManager
            val appInfo = mc?.packageName?.let { pm.getApplicationInfo(it, 0) }
            if (appInfo != null) pm.getApplicationLabel(appInfo).toString() else null
        } catch (_: Exception) { null }

        // 系统流档位（STREAM_MUSIC）。Apple Music 会话自报的 volume/maxVolume 是 0..100 的
        // 百分比，与系统档位（R4 实测 0..15）不同源，面板必须用这两个字段做读数与写入。
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val streamVol = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        val streamMax = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)

        return mapOf(
            "hasSession" to (mc != null),
            "clientPackage" to mc?.packageName,
            "clientLabel" to label,
            "isPlaying" to (st?.state == PlaybackState.STATE_PLAYING),
            "title" to md?.getString(MediaMetadata.METADATA_KEY_TITLE),
            "artist" to (
                    md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                        ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    ),
            "album" to md?.getString(MediaMetadata.METADATA_KEY_ALBUM),
            "durationMs" to durMs,
            "positionMs" to posMs.coerceAtLeast(0L),
            "volume" to mc?.playbackInfo?.currentVolume,
            "maxVolume" to mc?.playbackInfo?.maxVolume,
            "streamVolume" to streamVol,
            "streamMaxVolume" to streamMax
        )
    }

    fun currentArt(ctx: Context): ByteArray? {
        val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val comp = ComponentName(ctx, NotifAccess::class.java)
        val mc = try { SessionPicker.pick(msm.getActiveSessions(comp)) } catch (_: SecurityException) { null }
        val md = mc?.metadata ?: return null
        val bmp: Bitmap = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: return null
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return out.toByteArray()
    }
}

/** Minimal shared state flag so the Activity can reflect initial status. */
object ServiceState {
    @Volatile var isRunning: Boolean = false
}