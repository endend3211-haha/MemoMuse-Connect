package com.mcnext.museglasses.muse

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates BLE Pairing v5, MuseVmClient (Noise_XX + /chat/stream),
 * phone-mic WAV capture, and the local 127.0.0.1:18790 MemoMind bridge.
 */
class MuseGadgetManager private constructor(private val appCtx: Context) {
    companion object {
        private const val TAG = "MuseGadgetManager"
        @Volatile private var inst: MuseGadgetManager? = null

        fun getInstance(context: Context): MuseGadgetManager =
            inst ?: synchronized(this) {
                inst ?: MuseGadgetManager(context.applicationContext).also { inst = it }
            }
    }

    @Volatile var uiStatus: String = if (MuseGadgetStore.isPaired(appCtx)) "대기 중" else "미등록 (BLE 페어링 필요)"
        private set
    @Volatile var lastReply: String = ""
        private set
    @Volatile var lastQuery: String = ""
        private set
    @Volatile var isPairingAdvertising: Boolean = false
        private set

    private var pairingServer: BlePairingServer? = null
    private val recExecutor = Executors.newSingleThreadExecutor()
    private val liveExecutor = Executors.newSingleThreadExecutor()
    private val recording = AtomicBoolean(false)
    private val liveMode = AtomicBoolean(false)
    private val activeMode = AtomicBoolean(false)
    private val lastPluginHeartbeatMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val ttsSpeaking = AtomicBoolean(false)
    @Volatile private var lastSpokenReply = ""
    @Volatile private var avatarState: String = "off"

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false

    init {
        tts = TextToSpeech(appCtx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.KOREAN
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        ttsSpeaking.set(true)
                    }
                    override fun onDone(utteranceId: String?) {
                        ttsSpeaking.set(false)
                        if (liveMode.get() && vmClient.isConnected() && !recording.get()) {
                            scheduleNextLiveTurn(500L)
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        ttsSpeaking.set(false)
                        if (liveMode.get() && vmClient.isConnected() && !recording.get()) {
                            scheduleNextLiveTurn(500L)
                        }
                    }
                })
                ttsReady = true
            }
        }
        // Watchdog: auto-deactivate if plugin stops polling for 10 seconds
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor().scheduleAtFixedRate({
            if (activeMode.get() && lastPluginHeartbeatMs.get() > 0L) {
                val elapsed = System.currentTimeMillis() - lastPluginHeartbeatMs.get()
                if (elapsed > 10_000L) {
                    deactivateFromPlugin()
                }
            }
        }, 3, 3, java.util.concurrent.TimeUnit.SECONDS)
    }

    val bridge: MuseBridgeServer = MuseBridgeServer(
        onAskText = { msg ->
            if (!activeMode.get()) activateFromPlugin()
            vmClient.sendText(msg)
        },
        onVoiceTrigger = {
            if (!activeMode.get()) activateFromPlugin()
            togglePhoneVoiceQuery()
        },
        onLiveToggle = {
            if (!activeMode.get()) activateFromPlugin()
            toggleLiveMode()
        },
        onTtsToggle = { toggleTtsEnabled() },
        onActivate = { activateFromPlugin() },
        onDeactivate = { deactivateFromPlugin() },
    )

    val vmClient: MuseVmClient = MuseVmClient(
        context = appCtx,
        onUserQuery = { q ->
            lastQuery = q
            bridge.updateState(
                MuseGadgetStore.isPaired(appCtx),
                true,
                uiStatus,
                lastReply,
                false,
                liveMode.get(),
                avatarState,
                MuseGadgetStore.ttsEnabled(appCtx),
                q,
            )
        },
    ) { conn, status, reply, done ->
        uiStatus = status
        if (reply.isNotBlank()) lastReply = reply
        avatarState = deriveAvatarState(conn, status, reply, done)
        val ttsOn = MuseGadgetStore.ttsEnabled(appCtx)
        bridge.updateState(MuseGadgetStore.isPaired(appCtx), conn, status, reply, done, liveMode.get(), avatarState, ttsOn)
        if (done && reply.isNotBlank() && reply != lastSpokenReply) {
            lastSpokenReply = reply
            if (ttsOn) {
                speakReply(reply)
            } else if (liveMode.get() && conn && !recording.get()) {
                scheduleNextLiveTurn(1200L)
            }
        } else if (done && liveMode.get() && conn && !recording.get() && !ttsSpeaking.get()) {
            scheduleNextLiveTurn(1200L)
        }
    }

    fun toggleTtsEnabled(): Boolean {
        val next = !MuseGadgetStore.ttsEnabled(appCtx)
        MuseGadgetStore.setTtsEnabled(appCtx, next)
        if (!next) {
            ttsSpeaking.set(false)
            try { tts?.stop() } catch (_: Exception) {}
        }
        bridge.updateState(
            MuseGadgetStore.isPaired(appCtx),
            vmClient.isConnected(),
            uiStatus,
            lastReply,
            true,
            liveMode.get(),
            avatarState,
            next,
        )
        return next
    }

    private fun speakReply(text: String) {
        val engine = tts
        if (!ttsReady || engine == null) {
            if (liveMode.get() && vmClient.isConnected() && !recording.get()) {
                scheduleNextLiveTurn(1200L)
            }
            return
        }
        ttsSpeaking.set(true)
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "muse-${System.currentTimeMillis()}")
    }

    private fun deriveAvatarState(conn: Boolean, status: String, reply: String, done: Boolean): String {
        if (!MuseGadgetStore.isPaired(appCtx)) return "off"
        if (recording.get()) return "listening"
        if (!conn) return if (status.contains("오류") || status.contains("실패")) "error" else "boot"
        if (status.contains("전송 중") || status.contains("생각") || (!done && reply.isBlank())) return "thinking"
        if (!done && reply.isNotBlank()) return "speaking"
        if (done && reply.isNotBlank() && status == "준비 완료") return "happy"
        return "idle"
    }

    fun isLiveMode(): Boolean = liveMode.get()

    fun toggleLiveMode() {
        val next = !liveMode.get()
        liveMode.set(next)
        if (!next) {
            recording.set(false)
            ttsSpeaking.set(false)
            try { tts?.stop() } catch (_: Exception) {}
            uiStatus = if (vmClient.isConnected()) "라이브 대화 종료" else uiStatus
            avatarState = if (vmClient.isConnected()) "idle" else "off"
            bridge.updateState(MuseGadgetStore.isPaired(appCtx), vmClient.isConnected(), uiStatus, lastReply, true, false, avatarState)
            return
        }
        try { tts?.stop() } catch (_: Exception) {}
        ttsSpeaking.set(false)
        if (!vmClient.isConnected()) {
            liveMode.set(false)
            uiStatus = "Muse VM 미연결"
            bridge.updateState(MuseGadgetStore.isPaired(appCtx), false, uiStatus, lastReply, true, false, "error")
            return
        }
        uiStatus = "라이브 대화 시작 (말씀하세요)"
        avatarState = "listening"
        bridge.updateState(true, true, uiStatus, lastReply, false, true, "listening")
        if (!recording.get()) {
            recExecutor.execute { captureAndSendVoice() }
        }
    }

    private fun scheduleNextLiveTurn(delayMs: Long = 1200L) {
        liveExecutor.execute {
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
                return@execute
            }
            if (liveMode.get() && vmClient.isConnected() && !recording.get() && !ttsSpeaking.get()) {
                recExecutor.execute { captureAndSendVoice() }
            }
        }
    }

    fun start() {
        bridge.start()
        val ttsOn = MuseGadgetStore.ttsEnabled(appCtx)
        if (MuseGadgetStore.isPaired(appCtx)) {
            if (!activeMode.get()) {
                uiStatus = "초경량 대기 중 (플러그인 실행 시 자동 연결)"
                avatarState = "off"
                bridge.updateState(true, false, uiStatus, lastReply, true, false, "off", ttsOn, lastQuery)
            }
        } else {
            uiStatus = "미등록 (BLE 페어링 필요)"
            avatarState = "off"
            bridge.updateState(false, false, uiStatus, "", true, false, "off", ttsOn, "")
        }
    }

    fun activateFromPlugin() {
        lastPluginHeartbeatMs.set(System.currentTimeMillis())
        if (!MuseGadgetStore.isPaired(appCtx)) return
        if (activeMode.getAndSet(true)) return
        uiStatus = "Muse VM 연결 중..."
        avatarState = "boot"
        bridge.updateState(true, false, uiStatus, lastReply, true, liveMode.get(), "boot", MuseGadgetStore.ttsEnabled(appCtx), lastQuery)
        vmClient.start()
    }

    fun deactivateFromPlugin() {
        if (!activeMode.getAndSet(false)) return
        liveMode.set(false)
        recording.set(false)
        ttsSpeaking.set(false)
        try { tts?.stop() } catch (_: Exception) {}
        vmClient.stop()
        uiStatus = "초경량 대기 중 (플러그인 종료됨)"
        avatarState = "off"
        bridge.updateState(
            MuseGadgetStore.isPaired(appCtx),
            false,
            uiStatus,
            lastReply,
            true,
            false,
            "off",
            MuseGadgetStore.ttsEnabled(appCtx),
            lastQuery,
        )
    }

    fun startPairing(): Boolean {
        if (isPairingAdvertising) return true
        val srv = BlePairingServer(
            context = appCtx,
            onStatus = { st ->
                uiStatus = st
                bridge.updateState(MuseGadgetStore.isPaired(appCtx), vmClient.isConnected(), st, lastReply, true)
            },
            onPaired = { _ ->
                isPairingAdvertising = false
                pairingServer?.stop()
                pairingServer = null
                vmClient.start()
            },
        )
        val ok = srv.start()
        if (ok) {
            pairingServer = srv
            isPairingAdvertising = true
        }
        return ok
    }

    fun stopPairing() {
        isPairingAdvertising = false
        pairingServer?.stop()
        pairingServer = null
    }

    fun resetPairing() {
        stopPairing()
        vmClient.stop()
        MuseGadgetStore.clearPairing(appCtx)
        uiStatus = "미등록 (BLE 페어링 필요)"
        lastReply = ""
        bridge.updateState(false, false, uiStatus, "", true)
    }

    fun askText(message: String): Boolean = vmClient.sendText(message)

    fun togglePhoneVoiceQuery() {
        if (recording.get()) {
            recording.set(false)
            return
        }
        if (!vmClient.isConnected()) {
            uiStatus = "Muse VM 미연결"
            bridge.updateState(MuseGadgetStore.isPaired(appCtx), false, uiStatus, lastReply, true)
            return
        }
        recExecutor.execute { captureAndSendVoice() }
    }

    private fun captureAndSendVoice() {
        if (recording.getAndSet(true)) return
        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, rate),
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "RECORD_AUDIO permission missing", e)
            recording.set(false)
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            recording.set(false)
            return
        }

        val pcmOut = ByteArrayOutputStream()
        val buf = ShortArray(320)
        val byteBuf = ByteArray(640)
        var silentChunks = 0
        var heardSpeech = false
        val startMs = System.currentTimeMillis()

        try {
            rec.startRecording()
            avatarState = "listening"
            bridge.updateState(true, true, if (liveMode.get()) "라이브 듣는 중..." else "듣는 중... 말씀하세요", lastReply, false, liveMode.get(), "listening")
            while (recording.get() && System.currentTimeMillis() - startMs < 12_000L) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                var sumSq = 0.0
                for (i in 0 until n) {
                    val s = buf[i]
                    sumSq += s.toDouble() * s.toDouble()
                    byteBuf[i * 2] = (s.toInt() and 0xFF).toByte()
                    byteBuf[i * 2 + 1] = ((s.toInt() ushr 8) and 0xFF).toByte()
                }
                pcmOut.write(byteBuf, 0, n * 2)
                val rms = kotlin.math.sqrt(sumSq / n)
                if (rms > 450.0) {
                    heardSpeech = true
                    silentChunks = 0
                } else if (heardSpeech) {
                    silentChunks++
                    if (silentChunks >= 45) break // ~900 ms trailing silence
                }
            }
        } finally {
            recording.set(false)
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
        }

        val pcm = pcmOut.toByteArray()
        if (pcm.size < 3200) {
            if (liveMode.get() && vmClient.isConnected()) {
                avatarState = "listening"
                bridge.updateState(true, true, "라이브 대기 중... 말씀하세요", lastReply, true, true, "listening")
                scheduleNextLiveTurn()
            } else {
                avatarState = "idle"
                bridge.updateState(true, true, "준비 완료", lastReply, true, false, "idle")
            }
            return
        }
        val wav = buildWav(pcm, rate)
        avatarState = "thinking"
        bridge.updateState(true, true, "Muse 생각하는 중...", lastReply, false, liveMode.get(), "thinking")
        val ok = vmClient.sendVoiceWav(wav)
        if (!ok) {
            avatarState = "error"
            bridge.updateState(true, vmClient.isConnected(), "전송 실패", lastReply, true, liveMode.get(), "error")
        }
    }

    private fun buildWav(pcm: ByteArray, rate: Int): ByteArray {
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt(36 + pcm.size)
        hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
        hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
        hdr.putInt(16)
        hdr.putShort(1)
        hdr.putShort(1)
        hdr.putInt(rate)
        hdr.putInt(rate * 2)
        hdr.putShort(2)
        hdr.putShort(16)
        hdr.put("data".toByteArray(Charsets.US_ASCII))
        hdr.putInt(pcm.size)
        return hdr.array() + pcm
    }
}
