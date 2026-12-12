package com.tru1s.jellyfinremote

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Minimal HTTP server with CORS + preflight support.
 *
 * Control endpoints (POST):
 *   /play /pause /toggle /next /prev /seek?ms=120000 /volup /voldown /volume?index=50
 *   optional &pkg=<package> on /play /pause /toggle /next /prev /seek to target a specific player
 *   (default: prefer the session that is actually PLAYING)
 *
 * Launcher endpoints (POST; do not need an active media session):
 *   /open?url=<encoded>   -> ACTION_VIEW, e.g. a music.apple.com song link
 *   /search?q=<text>      -> ACTION_MEDIA_PLAY_FROM_SEARCH / ACTION_MEDIA_SEARCH
 *
 * Info endpoints (GET; require X-Secret):
 *   /sessions     -> JSON array (debug)
 *   /nowplaying   -> JSON object { title, artist, album, positionMs, durationMs, ... }
 *   /battery      -> JSON object { level, scale, charging, plugged }
 *   /art          -> image/jpeg (current album art)
 *
 * Requires header: X-Secret: <secret>  (NOT required for OPTIONS preflight)
 */
class TinyHttpServer(
    private val port: Int,
    private val secret: String,
    private val handler: (cmd: String, argMs: Long?, pkg: String?) -> Boolean,
    private val sessionsProvider: (() -> String)? = null,
    private val nowPlayingProvider: (() -> String)? = null,
    private val batteryProvider: (() -> String)? = null,
    private val artProvider: (() -> ByteArray?)? = null,
    private val launcher: ((kind: String, value: String) -> Boolean)? = null
) {
    private val running = AtomicBoolean(false)
    private val tag = "BridgeHttp"
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    // CORS headers
    private val corsHeaders: List<Pair<String, String>> = listOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Headers" to "X-Secret, Content-Type",
        "Access-Control-Allow-Methods" to "POST, GET, OPTIONS",
        "Access-Control-Max-Age" to "600"
    )

    fun start() {
        if (running.getAndSet(true)) return
        thread(name = "TinyHttpServer") {
            try {
                serverSocket = ServerSocket(port).apply { reuseAddress = true }
                while (running.get()) {
                    val socket = try { serverSocket?.accept() } catch (_: Exception) { null } ?: continue
                    pool.execute { handleClient(socket) }
                }
            } catch (_: Exception) {
            } finally {
                stop()
            }
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        pool.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val out = PrintWriter(s.getOutputStream(), true)

            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) { writeText(out, 400, "bad request"); return }
            val method = parts[0].uppercase(Locale.US)
            val url = parts[1]

            // headers
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim().lowercase(Locale.US)
                    val value = line.substring(idx + 1).trim()
                    headers[key] = value
                }
            }

            // OPTIONS preflight (no auth)
            if (method == "OPTIONS") {
                writeNoContent(out)
                return
            }

            val (path, query) = url.split("?", limit = 2).let { it[0] to it.getOrNull(1) }

            // ----- GET info endpoints (require secret) -----
            if (method == "GET") {
                val xSecret = headers["x-secret"] ?: ""
                if (xSecret != secret) { writeText(out, 401, "bad secret"); return }

                when {
                    path.equals("/sessions", ignoreCase = true) -> {
                        val json = sessionsProvider?.invoke() ?: "[]"
                        writeJson(out, 200, json); return
                    }
                    path.equals("/nowplaying", ignoreCase = true) -> {
                        val json = nowPlayingProvider?.invoke() ?: "{}"
                        writeJson(out, 200, json); return
                    }
                    path.equals("/battery", ignoreCase = true) -> {
                        val json = batteryProvider?.invoke() ?: "{\"level\":-1,\"scale\":100,\"charging\":false,\"plugged\":0}"
                        writeJson(out, 200, json); return
                    }
                    path.equals("/art", ignoreCase = true) -> {
                        val bytes = artProvider?.invoke()
                        if (bytes != null) {
                            // pass the OutputStream, not the Socket
                            writeBinary(out, s.getOutputStream(), 200, "image/jpeg", bytes)
                        } else {
                            writeText(out, 404, "no art")
                        }
                        return
                    }
                }
            }

            // ----- Control endpoints (POST; require secret) -----
            val xSecret = headers["x-secret"] ?: ""
            if (xSecret != secret) { writeText(out, 401, "bad secret"); return }
            if (method != "POST") { writeText(out, 405, "method not allowed"); return }

            val params = parseQuery(query)
            val pkg = params["pkg"]
            val ok = when (path.lowercase(Locale.US)) {
                "/play" -> handler("play", null, pkg)
                "/pause" -> handler("pause", null, pkg)
                "/toggle" -> handler("toggle", null, pkg)
                "/next" -> handler("next", null, pkg)
                "/prev" -> handler("prev", null, pkg)
                "/seek" -> handler("seek", params["ms"]?.toLongOrNull(), pkg)
                "/volup" -> handler("volup", null, null)
                "/voldown" -> handler("voldown", null, null)
                "/volume" -> handler("volume", params["index"]?.toLongOrNull(), null)
                // 启动类：不依赖当前媒体会话，纯粹把 intent 发给前台 App
                "/open" -> launcher?.invoke("url", params["url"] ?: "") ?: false
                "/search" -> launcher?.invoke("search", params["q"] ?: "") ?: false
                "/psearch" -> launcher?.invoke("psearch", params["q"] ?: "") ?: false
                else -> false
            }

            // 控制端点日志：记录来源 IP + UA，用于定位「谁在改音量」
            val client = s.inetAddress?.hostAddress ?: "?"
            val ua = (headers["user-agent"] ?: "-").take(100)
            if (ok) {
                Log.i(tag, "POST $path?${query ?: ""} <- $client UA=$ua")
                writeText(out, 200, "ok")
            } else {
                Log.w(tag, "POST $path?${query ?: ""} <- $client UA=$ua 失败")
                writeText(out, 400, "no active session")
            }
        }
    }

    private fun parseQuery(q: String?): Map<String, String> {
        if (q.isNullOrEmpty()) return emptyMap()
        return q.split("&").mapNotNull { kv ->
            val idx = kv.indexOf('=')
            if (idx < 0) null
            else URLDecoder.decode(kv.substring(0, idx), "UTF-8") to
                    URLDecoder.decode(kv.substring(idx + 1), "UTF-8")
        }.toMap()
    }

    private fun writeCommon(out: PrintWriter, code: Int, reason: String, headers: List<Pair<String, String>>) {
        out.print("HTTP/1.1 $code $reason\r\n")
        // CORS for all responses
        for ((k, v) in corsHeaders) out.print("$k: $v\r\n")
        for ((k, v) in headers) out.print("$k: $v\r\n")
    }

    private fun writeText(out: PrintWriter, code: Int, body: String) {
        val bytes = body.toByteArray()
        writeCommon(out, code, when (code) {
            200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; else -> "OK"
        }, listOf(
            "Content-Type" to "text/plain; charset=utf-8",
            "Content-Length" to bytes.size.toString(),
            "Cache-Control" to "no-store",
            "Connection" to "close"
        ))
        out.print("\r\n")
        out.print(body)
        out.flush()
    }

    private fun writeJson(out: PrintWriter, code: Int, json: String) {
        val bytes = json.toByteArray()
        writeCommon(out, code, if (code == 200) "OK" else "OK", listOf(
            "Content-Type" to "application/json; charset=utf-8",
            "Content-Length" to bytes.size.toString(),
            "Cache-Control" to "no-store",
            "Connection" to "close"
        ))
        out.print("\r\n")
        out.print(json)
        out.flush()
    }

    private fun writeBinary(out: PrintWriter, raw: java.io.OutputStream, code: Int, mime: String, bytes: ByteArray) {
        writeCommon(out, code, if (code == 200) "OK" else "OK", listOf(
            "Content-Type" to mime,
            "Content-Length" to bytes.size.toString(),
            "Cache-Control" to "no-store",
            "Connection" to "close"
        ))
        out.print("\r\n")
        out.flush()
        raw.write(bytes)
        raw.flush()
    }

    private fun writeNoContent(out: PrintWriter) {
        writeCommon(out, 204, "No Content", listOf(
            "Content-Length" to "0",
            "Cache-Control" to "no-store",
            "Connection" to "close"
        ))
        out.print("\r\n")
        out.flush()
    }
}
