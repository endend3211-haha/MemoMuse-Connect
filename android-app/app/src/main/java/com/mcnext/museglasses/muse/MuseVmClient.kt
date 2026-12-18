package com.mcnext.museglasses.muse

import android.content.Context
import android.util.Base64
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Full Muse Gadget VM Client over Noise_XX_25519_AESGCM_SHA256 + WebSocket (/v1/noise).
 * Connects with provisioned gadget credentials, subscribes to /chat/subscribe,
 * and sends voice/text turns via /chat/stream (device="mcu-wearable").
 */
class MuseVmClient(
    private val context: Context,
    private val onUserQuery: (String) -> Unit = {},
    private val onStateChanged: (connected: Boolean, status: String, reply: String, done: Boolean) -> Unit,
) {
    companion object {
        private const val TAG = "MuseVmClient"
        private val JSON_MT = "application/json; charset=utf-8".toMediaType()
    }

    private data class VmInfo(val vmWsUrl: String, val vmAuthToken: String, val vmId: String, val isDefault: Boolean)

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val executor = Executors.newCachedThreadPool()
    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)

    @Volatile private var ws: WebSocket? = null
    @Volatile private var transport: NoiseTransport? = null
    private val pendingHttp = ConcurrentHashMap<Long, CompletableFuture<Pair<Int, ByteArray>>>()
    private val httpBodies = ConcurrentHashMap<Long, ByteArrayOutputStream>()
    private val httpStatuses = ConcurrentHashMap<Long, Int>()

    private var controlStreamId: Long = 0
    private var chatSubStreamId: Long = 0
    private val chatLineBuf = StringBuilder()
    private val currentReply = StringBuilder()
    private val replySeq = AtomicLong(0)

    fun isConnected(): Boolean = connected.get()

    fun start() {
        if (running.getAndSet(true)) return
        executor.execute { connectLoop() }
    }

    fun stop() {
        running.set(false)
        connected.set(false)
        try {
            ws?.close(1000, "stopped")
        } catch (_: Exception) {
        }
        ws = null
        transport = null
    }

    private fun connectLoop() {
        var backoffMs = 2000L
        while (running.get()) {
            val creds = MuseGadgetStore.load(context)
            if (creds == null) {
                onStateChanged(false, "미등록 (BLE 페어링 필요)", "", true)
                Thread.sleep(3000)
                continue
            }
            try {
                onStateChanged(false, "Muse VM 연결 중...", "", true)
                val vms = fetchVmsOrRefresh(creds)
                val vm = vms.firstOrNull { it.vmId == creds.preferredVmId }
                    ?: vms.firstOrNull { it.isDefault }
                    ?: vms.firstOrNull()
                if (vm == null) {
                    onStateChanged(false, "사용 가능한 Muse VM 없음", "", true)
                    Thread.sleep(5000)
                    continue
                }
                backoffMs = 2000L
                runWsSession(creds, vm)
            } catch (e: Exception) {
                Log.w(TAG, "VM session error: ${e.message}")
                onStateChanged(false, "재연결 대기 중 (${e.message?.take(32)})", "", true)
            }
            connected.set(false)
            if (running.get()) {
                Thread.sleep(backoffMs)
                backoffMs = minOf(backoffMs * 2, 15000L)
            }
        }
    }

    private fun fetchVmsOrRefresh(creds: MuseCredentials): List<VmInfo> {
        var (vms, code) = fetchVms(creds.accessToken, creds.apiUrlV2)
        if (code == 401) {
            val refreshed = refreshDeviceToken(creds)
            if (refreshed != null) {
                val res = fetchVms(refreshed.first, creds.apiUrlV2)
                vms = res.first
            }
        }
        return vms
    }

    private fun fetchVms(accessToken: String, apiRoot: String): Pair<List<VmInfo>, Int> {
        val url = apiRoot.trimEnd('/') + "/fetch_vms"
        val req = Request.Builder()
            .url(url)
            .get()
            .addHeader("Authorization", "Bearer $accessToken")
            .addHeader("X-API-Version", "1.0.0")
            .addHeader("User-Agent", "musegadget/1.0.0 (Android)")
            .build()
        http.newCall(req).execute().use { resp ->
            val code = resp.code
            if (!resp.isSuccessful) return emptyList<VmInfo>() to code
            val body = resp.body?.string() ?: return emptyList<VmInfo>() to code
            val json = JSONObject(body)
            val arr = json.optJSONArray("vm_list") ?: return emptyList<VmInfo>() to code
            val list = mutableListOf<VmInfo>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val wsUrl = o.optString("vm_ws_url").ifBlank { o.optString("vm_url") }
                val tok = o.optString("vm_auth_token")
                if (wsUrl.isNotBlank() && tok.isNotBlank()) {
                    list.add(VmInfo(wsUrl, tok, o.optString("vm_id"), o.optBoolean("default", false)))
                }
            }
            return list to code
        }
    }

    private fun refreshDeviceToken(creds: MuseCredentials): Pair<String, String>? {
        val rawRefresh = creds.refreshToken.substringAfterLast(':')
        val body = JSONObject().apply {
            put("device_id", creds.deviceId)
            put("sdk_token", MuseGadgetStore.sdkToken(context))
        }
        val req = Request.Builder()
            .url(creds.apiUrlV2.trimEnd('/') + "/device_token/refresh")
            .post(body.toString().toRequestBody(JSON_MT))
            .addHeader("Authorization", "Bearer hatch_refresh:$rawRefresh")
            .addHeader("User-Agent", "musegadget/1.0.0 (Android)")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val raw = resp.body?.string() ?: return null
            var j = JSONObject(raw)
            j.optJSONObject("payload")?.let { j = it }
            val newAcc = j.optString("access_token")
            val newRef = j.optString("refresh_token")
            if (newAcc.isNotBlank() && newRef.isNotBlank()) {
                MuseGadgetStore.updateTokens(context, newAcc, newRef)
                return newAcc to newRef
            }
            return null
        }
    }

    private fun runWsSession(creds: MuseCredentials, vm: VmInfo) {
        val host = creds.noiseHost.ifBlank { "hatch.metaaivm.com" }
        val encodedVmId = java.net.URLEncoder.encode(vm.vmId, "UTF-8")
        val wsUrl = "wss://$host/v1/noise?vm_id=$encodedVmId"
        Log.i(TAG, "Connecting Noise WS: $wsUrl")

        val closedLatch = CompletableFuture<Unit>()
        val hsMsg2 = CompletableFuture<ByteArray>()
        var handshakeDone = false

        val req = Request.Builder()
            .url(wsUrl)
            .addHeader("Authorization", "Bearer ${vm.vmAuthToken}")
            .build()

        val socket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                try {
                    val noise = NoiseXXInitiator()
                    noise.initialize()
                    val msg1 = noise.writeMessage1()
                    webSocket.send(msg1.toByteString())

                    executor.execute {
                        try {
                            val m2 = hsMsg2.get(15, TimeUnit.SECONDS)
                            noise.readMessage2(m2)
                            val msg3 = noise.writeMessage3()
                            webSocket.send(msg3.toByteString())
                            val (sendC, recvC) = noise.split()
                            transport = NoiseTransport(sendC, recvC)
                            handshakeDone = true
                            onNoiseConnected(creds)
                        } catch (e: Exception) {
                            Log.e(TAG, "Noise handshake failed", e)
                            webSocket.close(1002, "handshake fail")
                            closedLatch.complete(Unit)
                        }
                    }
                } catch (e: Exception) {
                    closedLatch.complete(Unit)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!handshakeDone) {
                    hsMsg2.complete(bytes.toByteArray())
                    return
                }
                val t = transport ?: return
                try {
                    val sf = t.decryptServiceFrame(bytes.toByteArray()) ?: return
                    handleServiceFrame(sf)
                } catch (e: Exception) {
                    Log.w(TAG, "decryptServiceFrame error: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "WS failure: ${t.message} code=${response?.code}")
                hsMsg2.completeExceptionally(t)
                closedLatch.complete(Unit)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closedLatch.complete(Unit)
            }
        })
        ws = socket
        closedLatch.get()
        connected.set(false)
        transport = null
    }

    private fun onNoiseConnected(creds: MuseCredentials) {
        val t = transport ?: return
        val s = ws ?: return

        // 1. Open control stream and send link.register
        controlStreamId = t.nextStreamId()
        val regJson = JSONObject().apply {
            put("type", "req")
            put("id", UUID.randomUUID().toString())
            put("method", "link.register")
            put("params", JSONObject().apply {
                put("device_id", creds.nodeId)
                put("model_id", "muse-memomind-android")
                put("model_name", "Muse MemoMind Glasses")
                put("commands", JSONObject())
            })
        }.toString().toByteArray(Charsets.UTF_8)
        val regFramed = ByteBuffer.allocate(4 + regJson.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(regJson.size).put(regJson).array()

        val ctrlReq = NoiseProto.ServiceFrame(
            streamId = controlStreamId,
            request = NoiseProto.AppRequest(
                verb = "POST",
                path = "/api/gadget/control",
                headers = listOf(NoiseProto.Header("Content-Type", "application/json")),
                body = regFramed,
                endBody = false,
            ),
        )
        t.encryptServiceFrame(NoiseProto.SERVICE_GADGET, ctrlReq).forEach { s.send(it.toByteString()) }

        // 2. Subscribe to /chat/subscribe NDJSON event stream
        chatSubStreamId = t.nextStreamId()
        val subReq = NoiseProto.ServiceFrame(
            streamId = chatSubStreamId,
            request = NoiseProto.AppRequest(
                verb = "POST",
                path = "/chat/subscribe",
                headers = listOf(
                    NoiseProto.Header("Content-Type", "application/json"),
                    NoiseProto.Header("Accept", "application/x-ndjson"),
                ),
                body = "{}".toByteArray(Charsets.UTF_8),
                endBody = true,
            ),
        )
        t.encryptServiceFrame(NoiseProto.SERVICE_DAEMON, subReq).forEach { s.send(it.toByteString()) }

        connected.set(true)
        onStateChanged(true, "준비 완료 (Muse 연결됨)", "", true)
    }

    private fun handleServiceFrame(sf: NoiseProto.ServiceFrame) {
        val sid = sf.streamId
        if (sid == chatSubStreamId) {
            sf.response?.body?.let { feedChatBytes(it) }
            sf.bodyChunk?.data?.let { feedChatBytes(it) }
            return
        }
        if (sid == controlStreamId) return

        sf.response?.let { r ->
            httpStatuses[sid] = r.status
            val buf = httpBodies.getOrPut(sid) { ByteArrayOutputStream() }
            if (r.body.isNotEmpty()) buf.write(r.body)
            if (r.endBody) finishPendingHttp(sid)
        }
        sf.bodyChunk?.let { bc ->
            val buf = httpBodies.getOrPut(sid) { ByteArrayOutputStream() }
            if (bc.data.isNotEmpty()) buf.write(bc.data)
            if (bc.endBody) finishPendingHttp(sid)
        }
        sf.reset?.let {
            pendingHttp.remove(sid)?.complete(500 to ByteArray(0))
            httpBodies.remove(sid)
            httpStatuses.remove(sid)
        }
    }

    private fun finishPendingHttp(sid: Long) {
        val st = httpStatuses.remove(sid) ?: 200
        val body = httpBodies.remove(sid)?.toByteArray() ?: ByteArray(0)
        pendingHttp.remove(sid)?.complete(st to body)
    }

    private fun feedChatBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        chatLineBuf.append(bytes.toString(Charsets.UTF_8))
        while (true) {
            val nl = chatLineBuf.indexOf('\n')
            if (nl < 0) break
            val line = chatLineBuf.substring(0, nl).trim()
            chatLineBuf.delete(0, nl + 1)
            if (line.isNotEmpty()) handleChatEvent(line)
        }
    }

    private fun handleChatEvent(line: String) {
        val j = try { JSONObject(line) } catch (_: Exception) { return }
        val ev = j.optString("event").ifBlank { j.optString("type") }
        val data = j.optJSONObject("payload") ?: j.optJSONObject("data") ?: j
        when (ev) {
            "message.user" -> {
                val rawQ = data.optString("display_text")
                    .ifBlank { data.optString("text") }
                    .ifBlank { data.optString("content") }
                val q = rawQ.replace(Regex("\\s*\\[file:[^\\]]*\\]", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (q.isNotBlank()) {
                    onUserQuery(q)
                }
            }
            "agent.status", "task.status" -> {
                val txt = data.optString("activity_text").ifBlank { data.optString("status") }
                if (txt.equals("completed", ignoreCase = true) || txt.equals("done", ignoreCase = true)) {
                    onStateChanged(true, "준비 완료", currentReply.toString(), true)
                } else if (txt.isNotBlank()) {
                    onStateChanged(true, txt, currentReply.toString(), false)
                }
            }
            "delta.message_start" -> {
                currentReply.clear()
                onStateChanged(true, "Muse 답변 중...", "", false)
            }
            "delta.text_append" -> {
                val delta = data.optString("text").ifBlank { data.optString("delta") }
                if (delta.isNotEmpty()) {
                    currentReply.append(delta)
                    onStateChanged(true, "Muse 답변 중...", currentReply.toString(), false)
                }
            }
            "delta.message_done", "message.assistant" -> {
                val full = data.optString("display_text")
                    .ifBlank { data.optString("text") }
                    .ifBlank { data.optString("content") }
                if (full.isNotBlank()) {
                    currentReply.clear()
                    currentReply.append(full)
                }
                if (currentReply.isNotEmpty()) {
                    replySeq.incrementAndGet()
                    onStateChanged(true, "준비 완료 (Muse 연결됨)", currentReply.toString(), true)
                }
            }
        }
    }

    fun sendText(message: String): Boolean {
        val t = transport ?: return false
        val s = ws ?: return false
        val creds = MuseGadgetStore.load(context) ?: return false
        if (!connected.get()) return false
        onUserQuery(message)

        val body = JSONObject().apply {
            put("message", message)
            put("output_modality", "text")
            put("device_id", creds.nodeId)
            put("device", "mcu-wearable")
        }.toString().toByteArray(Charsets.UTF_8)

        return postChatStream(t, s, body)
    }

    fun sendVoiceWav(wavBytes: ByteArray, prompt: String = ""): Boolean {
        val t = transport ?: return false
        val s = ws ?: return false
        val creds = MuseGadgetStore.load(context) ?: return false
        if (!connected.get() || wavBytes.isEmpty()) return false

        val items = JSONArray().apply {
            if (prompt.isNotBlank()) {
                put(JSONObject().apply {
                    put("type", "text")
                    put("text", prompt)
                })
            }
            put(JSONObject().apply {
                put("type", "file")
                put("mime_type", "audio/wav")
                put("filename", "voice_note.wav")
                put("data_base64", Base64.encodeToString(wavBytes, Base64.NO_WRAP))
            })
        }
        val body = JSONObject().apply {
            put("message", prompt)
            put("output_modality", "text")
            put("device_id", creds.nodeId)
            put("device", "mcu-wearable")
            put("items", items)
        }.toString().toByteArray(Charsets.UTF_8)

        return postChatStream(t, s, body)
    }

    private fun postChatStream(t: NoiseTransport, s: WebSocket, body: ByteArray): Boolean {
        val sid = t.nextStreamId()
        val fut = CompletableFuture<Pair<Int, ByteArray>>()
        pendingHttp[sid] = fut
        onStateChanged(true, "Muse에게 전송 중...", "", false)
        val sf = NoiseProto.ServiceFrame(
            streamId = sid,
            request = NoiseProto.AppRequest(
                verb = "POST",
                path = "/chat/stream",
                headers = listOf(NoiseProto.Header("Content-Type", "application/json")),
                body = body,
                endBody = true,
            ),
        )
        t.encryptServiceFrame(NoiseProto.SERVICE_DAEMON, sf).forEach { s.send(it.toByteString()) }
        return try {
            val (code, _) = fut.get(15, TimeUnit.SECONDS)
            code in 200..299
        } catch (e: Exception) {
            pendingHttp.remove(sid)
            false
        }
    }
}
