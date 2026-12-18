package com.mcnext.museglasses.muse

import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight local HTTP bridge on 127.0.0.1:18790 so MemoMind PhoneSDK (.mmpkg WebView)
 * can poll status/replies and send text/voice triggers to MuseVmClient.
 */
class MuseBridgeServer(
    private val onAskText: (String) -> Boolean,
    private val onVoiceTrigger: () -> Unit,
    private val onLiveToggle: () -> Unit,
    private val onTtsToggle: () -> Unit,
    private val onActivate: () -> Unit,
    private val onDeactivate: () -> Unit,
) {
    companion object {
        private const val TAG = "MuseBridgeServer"
        const val PORT = 18790
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    @Volatile private var paired = false
    @Volatile private var connected = false
    @Volatile private var live = false
    @Volatile private var tts = true
    @Volatile private var avatarState = "off"
    @Volatile private var status = "대기 중"
    @Volatile private var query = ""
    @Volatile private var reply = ""
    @Volatile private var replyDone = true
    private val seq = AtomicLong(0)

    fun updateState(
        isPaired: Boolean,
        isConnected: Boolean,
        statusText: String,
        replyText: String,
        done: Boolean,
        isLive: Boolean = live,
        avatar: String = avatarState,
        isTts: Boolean = tts,
        queryText: String = query,
    ) {
        paired = isPaired
        connected = isConnected
        live = isLive
        tts = isTts
        avatarState = avatar
        status = statusText
        if (queryText.isNotBlank()) query = queryText
        if (replyText.isNotBlank()) reply = replyText
        replyDone = done
        seq.incrementAndGet()
    }

    fun start() {
        if (running.getAndSet(true)) return
        pool.execute {
            try {
                val ss = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                Log.i(TAG, "Local Muse bridge listening on 127.0.0.1:$PORT")
                while (running.get()) {
                    val sock = ss.accept()
                    pool.execute { handleClient(sock) }
                }
            } catch (e: Exception) {
                if (running.get()) Log.e(TAG, "Bridge server error", e)
            }
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun handleClient(sock: Socket) {
        sock.use { s ->
            s.soTimeout = 5000
            val inp = java.io.BufferedInputStream(s.getInputStream())
            fun readAsciiLine(): String? {
                val out = java.io.ByteArrayOutputStream()
                var b = inp.read()
                if (b < 0) return null
                while (b >= 0) {
                    if (b == '\n'.code) break
                    if (b != '\r'.code) out.write(b)
                    b = inp.read()
                }
                return out.toString("ISO-8859-1")
            }

            val reqLine = readAsciiLine() ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore("?")
            val queryStr = rawTarget.substringAfter("?", "")

            var contentLen = 0
            while (true) {
                val line = readAsciiLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLen = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }
            val bodyStr = if (contentLen > 0) {
                val buf = ByteArray(contentLen)
                var read = 0
                while (read < contentLen) {
                    val r = inp.read(buf, read, contentLen - read)
                    if (r < 0) break
                    read += r
                }
                String(buf, 0, read, Charsets.UTF_8)
            } else ""

            val respJson: String = when {
                method == "OPTIONS" -> "{}"
                method == "GET" && path == "/status" -> {
                    if (queryStr.contains("active=1")) onActivate()
                    JSONObject().apply {
                        put("ok", true)
                        put("paired", paired)
                        put("connected", connected)
                        put("live", live)
                        put("tts", tts)
                        put("avatarState", avatarState)
                        put("status", status)
                        put("query", query)
                        put("reply", reply)
                        put("done", replyDone)
                        put("seq", seq.get())
                    }.toString()
                }
                method == "POST" && path == "/activate" -> {
                    onActivate()
                    JSONObject().apply { put("ok", true) }.toString()
                }
                method == "POST" && path == "/deactivate" -> {
                    onDeactivate()
                    JSONObject().apply { put("ok", true) }.toString()
                }
                method == "POST" && path == "/ask" -> {
                    val msg = try {
                        val j = JSONObject(bodyStr)
                        j.optString("message").ifBlank { j.optString("text") }
                    } catch (_: Exception) { "" }
                    val sent = if (msg.isNotBlank()) onAskText(msg) else false
                    JSONObject().apply { put("ok", sent) }.toString()
                }
                method == "POST" && path == "/voice" -> {
                    onVoiceTrigger()
                    JSONObject().apply { put("ok", true) }.toString()
                }
                method == "POST" && path == "/live" -> {
                    onLiveToggle()
                    JSONObject().apply { put("ok", true); put("live", live) }.toString()
                }
                method == "POST" && path == "/tts" -> {
                    onTtsToggle()
                    JSONObject().apply { put("ok", true); put("tts", tts) }.toString()
                }
                else -> JSONObject().apply { put("ok", false); put("error", "not_found") }.toString()
            }

            val bodyBytes = respJson.toByteArray(Charsets.UTF_8)
            val hdr = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
                append("Access-Control-Allow-Headers: Content-Type\r\n")
                append("Content-Length: ${bodyBytes.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            s.getOutputStream().apply {
                write(hdr.toByteArray(Charsets.US_ASCII))
                write(bodyBytes)
                flush()
            }
        }
    }
}
