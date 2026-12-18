package com.mcnext.museglasses.muse

import android.util.Base64
import org.json.JSONObject
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class PairingException(val status: String) : Exception(status)

/**
 * Exact Kotlin port of Muse Gadget BLE pairing protocol v5 (community mode, confirm_app).
 * Wire format, transcript, HKDF-SHA256 key schedule, and AES-GCM record framing match
 * muse-gadget-sdk/linux/src/musegadget/pairing.py and esp32/main/link_pairing.c.
 */
class PairingSession(
    private val nodeId: String,
    private val deviceId: String,
    private val mac: String,
    private val firmwareVersion: String,
    private val sdkToken: String?,
) {
    companion object {
        const val PAIRING_VERSION = 5
        const val PAIRING_MODEL = "hatch_link"
        const val PAIRING_SUITE = "p256-hkdf-sha256-aes-gcm-v1"
        const val POLICY_APP = "confirm_app"
        const val AUTH_COMMUNITY = "none"

        private const val RECORD_LABEL = "hatch-link ble setup v1"
        private val SESSION_ID_LABEL = "hatch-link session id v1".toByteArray(Charsets.UTF_8)

        private const val CLIENT_FINISHED_TIMEOUT_MS = 60_000L
        private const val CONFIRMED_TIMEOUT_MS = 120_000L
        private const val PROVISIONING_TIMEOUT_MS = 120_000L

        const val ERROR_INVALID_HELLO = "error_pairing_invalid_hello"
        const val ERROR_DECRYPT = "error_pairing_decrypt"

        private const val P256_POINT_BYTES = 65
        private const val NONCE_BYTES = 16
        private const val SESSION_ID_BYTES = 16
        private const val TAG_BYTES = 16
        private const val TO_DEVICE = 0
        private const val FROM_DEVICE = 1

        fun b64UrlEncode(data: ByteArray): String =
            Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

        fun b64UrlDecode(text: String, maxChars: Int = 4096): ByteArray {
            if (text.isEmpty() || text.length > maxChars || text.length % 4 == 1) {
                throw IllegalArgumentException("invalid base64url length")
            }
            if (!text.matches(Regex("[A-Za-z0-9_-]+"))) {
                throw IllegalArgumentException("invalid base64url chars")
            }
            return Base64.decode(text, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        }
    }

    enum class State { IDLE, WAIT_CLIENT_FINISHED, READY, PROVISIONING }

    private val lock = Any()
    private val rng = SecureRandom()
    private var state = State.IDLE
    private var deadlineMs = 0L
    private var generation = 0
    private var rxKey: ByteArray? = null
    private var txKey: ByteArray? = null
    private var sessionIdB64 = ""
    private var rxCounter = 0L
    private var txCounter = 0L

    fun deviceInfoFields(): Map<String, Any> = mapOf(
        "device_id" to deviceId,
        "mac" to mac,
        "model" to PAIRING_MODEL,
        "pairing_protocol" to PAIRING_VERSION,
        "pairing_auth" to AUTH_COMMUNITY,
        "pairing_auth_epoch" to 0,
        "pairing_policy" to POLICY_APP,
    )

    val confirmed: Boolean
        get() = synchronized(lock) {
            expireLocked()
            state == State.READY || state == State.PROVISIONING
        }

    fun reset() {
        synchronized(lock) { resetLocked() }
    }

    fun handleHello(msg: JSONObject): JSONObject {
        val ver = msg.opt("version")
        if (ver !is Number || ver.toInt() != PAIRING_VERSION ||
            msg.optString("pairing_auth") != AUTH_COMMUNITY ||
            msg.optString("pairing_policy") != POLICY_APP
        ) {
            throw PairingException(ERROR_INVALID_HELLO)
        }

        synchronized(lock) {
            resetLocked()
            val mobilePubBytes: ByteArray
            val mobileNonce: ByteArray
            val peerPub: ECPublicKey
            try {
                mobilePubBytes = b64UrlDecode(msg.optString("mobile_pub"))
                mobileNonce = b64UrlDecode(msg.optString("mobile_nonce"))
                if (mobilePubBytes.size != P256_POINT_BYTES ||
                    mobilePubBytes[0] != 0x04.toByte() ||
                    mobileNonce.size != NONCE_BYTES
                ) {
                    throw IllegalArgumentException("invalid hello key material")
                }
                peerPub = decodeUncompressedP256(mobilePubBytes)
            } catch (_: Exception) {
                resetLocked()
                throw PairingException(ERROR_INVALID_HELLO)
            }

            val kpg = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"), rng)
            }
            val kp = kpg.generateKeyPair()
            val devicePubBytes = encodeUncompressedP256(kp.public as ECPublicKey)
            val deviceNonce = ByteArray(NONCE_BYTES).also { rng.nextBytes(it) }

            val mobilePubB64 = b64UrlEncode(mobilePubBytes)
            val devicePubB64 = b64UrlEncode(devicePubBytes)
            val mobileNonceB64 = b64UrlEncode(mobileNonce)
            val deviceNonceB64 = b64UrlEncode(deviceNonce)

            val transcript = listOf(
                "hatch-link-pairing-v$PAIRING_VERSION",
                "version=$PAIRING_VERSION",
                "initiator_role=mobile",
                "responder_role=link",
                "device_id=$deviceId",
                "node_id=$nodeId",
                "mac=$mac",
                "model=$PAIRING_MODEL",
                "firmware_version=$firmwareVersion",
                "selected_cipher_suite=$PAIRING_SUITE",
                "pairing_auth=$AUTH_COMMUNITY",
                "pairing_auth_epoch=0",
                "pairing_policy=$POLICY_APP",
                "confirm_timeout_seconds=0",
                "mobile_pub=$mobilePubB64",
                "device_pub=$devicePubB64",
                "mobile_nonce=$mobileNonceB64",
                "device_nonce=$deviceNonceB64",
            ).joinToString("\n")

            val transcriptHash = sha256(transcript.toByteArray(Charsets.UTF_8))
            val ka = KeyAgreement.getInstance("ECDH").apply {
                init(kp.private)
                doPhase(peerPub, true)
            }
            val ecdhSecret = ka.generateSecret()

            val salt = sha256(mobileNonce + deviceNonce + transcriptHash)
            val prk = hkdfExtract(salt, ecdhSecret)
            val sessionSecret = hkdfExpand(prk, RECORD_LABEL.toByteArray(Charsets.UTF_8), 32)
            rxKey = hkdfExpand(sessionSecret, "mobile->device".toByteArray(Charsets.UTF_8), 32)
            txKey = hkdfExpand(sessionSecret, "device->mobile".toByteArray(Charsets.UTF_8), 32)
            val sessionId = sha256(SESSION_ID_LABEL + transcriptHash + ecdhSecret).copyOf(SESSION_ID_BYTES)

            sessionIdB64 = b64UrlEncode(sessionId)
            rxCounter = 0
            txCounter = 0
            state = State.WAIT_CLIENT_FINISHED
            deadlineMs = nowMs() + CLIENT_FINISHED_TIMEOUT_MS

            return JSONObject().apply {
                put("type", "pairing_ready")
                put("version", PAIRING_VERSION)
                put("device_id", deviceId)
                put("node_id", nodeId)
                put("mac", mac)
                put("model", PAIRING_MODEL)
                put("firmware_version", firmwareVersion)
                put("pairing_auth", AUTH_COMMUNITY)
                put("pairing_auth_epoch", 0)
                put("pairing_policy", POLICY_APP)
                put("device_pub", devicePubB64)
                put("device_nonce", deviceNonceB64)
                put("transcript_hash", b64UrlEncode(transcriptHash))
                put("session_id", sessionIdB64)
            }
        }
    }

    fun decrypt(envelope: JSONObject): String {
        synchronized(lock) {
            if (expireLocked() || state == State.IDLE) {
                resetLocked()
                throw PairingException(ERROR_DECRYPT)
            }
            try {
                if (envelope.optString("session_id") != sessionIdB64) {
                    throw IllegalArgumentException("wrong session")
                }
                val counterStr = envelope.optString("counter")
                val counter = counterStr.toLongOrNull() ?: throw IllegalArgumentException("bad counter")
                if (counter != rxCounter) {
                    throw IllegalArgumentException("unexpected counter")
                }
                val ct = b64UrlDecode(envelope.optString("ciphertext"), 16384)
                val tag = b64UrlDecode(envelope.optString("tag"))
                if (tag.size != TAG_BYTES) throw IllegalArgumentException("bad tag")

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(rxKey!!, "AES"),
                    GCMParameterSpec(128, recordNonce(TO_DEVICE, counter)),
                )
                cipher.updateAAD(recordAad(sessionIdB64, TO_DEVICE, counter))
                val pt = cipher.doFinal(ct + tag)
                rxCounter++
                return pt.toString(Charsets.UTF_8)
            } catch (_: Exception) {
                resetLocked()
                throw PairingException(ERROR_DECRYPT)
            }
        }
    }

    fun handleClientFinished(cmd: JSONObject): Int {
        synchronized(lock) {
            val ok = cmd.length() == 1 &&
                cmd.optString("action") == "pairing_client_finished" &&
                !expireLocked() &&
                state == State.WAIT_CLIENT_FINISHED &&
                rxCounter == 1L
            if (!ok) {
                resetLocked()
                return 0
            }
            generation++
            state = State.READY
            deadlineMs = nowMs() + CONFIRMED_TIMEOUT_MS
            return generation
        }
    }

    fun markProvisioning(): Int {
        synchronized(lock) {
            if (!expireLocked() && state == State.READY) {
                generation++
                state = State.PROVISIONING
                deadlineMs = nowMs() + PROVISIONING_TIMEOUT_MS
            }
            return if (state == State.PROVISIONING) generation else 0
        }
    }

    fun isCurrentProvisioning(gen: Int): Boolean = synchronized(lock) {
        gen != 0 && gen == generation && !expireLocked() && state == State.PROVISIONING
    }

    fun encryptJson(plaintext: String, gen: Int = 0): JSONObject? {
        synchronized(lock) {
            if ((gen != 0 && gen != generation) || expireLocked() || state == State.IDLE) {
                return null
            }
            val key = txKey ?: return null
            val counter = txCounter
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, recordNonce(FROM_DEVICE, counter)),
            )
            cipher.updateAAD(recordAad(sessionIdB64, FROM_DEVICE, counter))
            val sealed = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            txCounter++
            val ct = sealed.copyOfRange(0, sealed.size - TAG_BYTES)
            val tag = sealed.copyOfRange(sealed.size - TAG_BYTES, sealed.size)
            return JSONObject().apply {
                put("type", "pairing_encrypted")
                put("session_id", sessionIdB64)
                put("counter", counter.toString())
                put("ciphertext", b64UrlEncode(ct))
                put("tag", b64UrlEncode(tag))
            }
        }
    }

    fun encryptStatus(status: String, gen: Int = 0): JSONObject? {
        val msg = JSONObject().apply {
            put("type", "status")
            put("status", status)
            if (!sdkToken.isNullOrBlank() && status == "pairing_confirmed") {
                put("sdk_token", sdkToken)
            }
        }
        return encryptJson(msg.toString(), gen)
    }

    private fun resetLocked() {
        generation++
        clearLocked()
    }

    private fun clearLocked() {
        state = State.IDLE
        deadlineMs = 0L
        rxKey = null
        txKey = null
        sessionIdB64 = ""
        rxCounter = 0
        txCounter = 0
    }

    private fun expireLocked(): Boolean {
        if (state == State.IDLE || nowMs() <= deadlineMs) return false
        clearLocked()
        return true
    }

    private fun nowMs(): Long = android.os.SystemClock.elapsedRealtime()

    private fun recordNonce(dir: Int, counter: Long): ByteArray {
        val out = ByteArray(12)
        out[0] = dir.toByte()
        for (i in 0 until 8) {
            out[4 + i] = ((counter ushr ((7 - i) * 8)) and 0xFF).toByte()
        }
        return out
    }

    private fun recordAad(sidB64: String, dir: Int, counter: Long): ByteArray {
        val arrow = if (dir == TO_DEVICE) "m2d" else "d2m"
        return "$RECORD_LABEL|$sidB64|$arrow|$counter".toByteArray(Charsets.UTF_8)
    }

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray =
        hmacSha256(salt, ikm)

    private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val out = ByteArray(length)
        var t = ByteArray(0)
        var off = 0
        var counter = 1
        while (off < length) {
            t = hmacSha256(prk, t + info + byteArrayOf(counter.toByte()))
            val take = minOf(t.size, length - off)
            System.arraycopy(t, 0, out, off, take)
            off += take
            counter++
        }
        return out
    }

    private fun encodeUncompressedP256(pub: ECPublicKey): ByteArray {
        val x = toFixed32(pub.w.affineX)
        val y = toFixed32(pub.w.affineY)
        return byteArrayOf(0x04) + x + y
    }

    private fun decodeUncompressedP256(bytes: ByteArray): ECPublicKey {
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        val params = AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
        val spec = ECPublicKeySpec(ECPoint(x, y), params)
        return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
    }

    private fun toFixed32(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }
}
