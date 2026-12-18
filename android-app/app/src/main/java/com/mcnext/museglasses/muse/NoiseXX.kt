package com.mcnext.museglasses.muse

import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Exact Kotlin port of muse-gadget-sdk Noise_XX_25519_AESGCM_SHA256 +
 * NoiseTransportFrame / ServiceEnvelope protobuf framing.
 */
class NoiseProtocolException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class NoiseCipherState {
    private var key: ByteArray? = null
    private var nonce: Long = 0
    private var poisoned = false
    private val lock = Any()

    fun initializeKey(rawKey: ByteArray) {
        synchronized(lock) {
            if (poisoned) throw NoiseProtocolException("CipherState poisoned")
            require(rawKey.size == 32) { "AES-GCM key must be 32 bytes" }
            key = rawKey.copyOf()
            nonce = 0
        }
    }

    fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray = synchronized(lock) {
        if (poisoned) throw NoiseProtocolException("CipherState poisoned")
        val k = key ?: return plaintext
        val n = nextNonceLocked()
        try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, buildIv(n)))
            c.updateAAD(ad)
            c.doFinal(plaintext)
        } catch (e: Exception) {
            poisoned = true
            throw NoiseProtocolException("encrypt failed", e)
        }
    }

    fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray = synchronized(lock) {
        if (poisoned) throw NoiseProtocolException("CipherState poisoned")
        val k = key ?: return ciphertext
        val n = nextNonceLocked()
        try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, buildIv(n)))
            c.updateAAD(ad)
            c.doFinal(ciphertext)
        } catch (e: Exception) {
            poisoned = true
            throw NoiseProtocolException("decrypt failed", e)
        }
    }

    private fun nextNonceLocked(): Long {
        if (nonce >= (1L shl 53) - 1L) {
            poisoned = true
            throw NoiseProtocolException("nonce exhausted")
        }
        return nonce++
    }

    private fun buildIv(n: Long): ByteArray {
        val iv = ByteArray(12)
        for (i in 0 until 8) {
            iv[4 + i] = ((n ushr ((7 - i) * 8)) and 0xFF).toByte()
        }
        return iv
    }
}

class NoiseXXInitiator {
    companion object {
        private val PROTOCOL_NAME = "Noise_XX_25519_AESGCM_SHA256".toByteArray(Charsets.US_ASCII)
        private const val DH_LEN = 32
        private const val TAG_LEN = 16
        private const val MIN_MSG2_LEN = DH_LEN + (DH_LEN + TAG_LEN) + TAG_LEN

        // ASN.1 prefixes for raw 32-byte X25519 keys on Android Conscrypt (API 33+)
        private val X509_PREFIX = byteArrayOf(
            0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x6E, 0x03, 0x21, 0x00
        )
        private val PKCS8_PREFIX = byteArrayOf(
            0x30, 0x2E, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x6E, 0x04, 0x22, 0x04, 0x20
        )

        private fun x25519Algo(): String = try {
            KeyPairGenerator.getInstance("X25519")
            "X25519"
        } catch (_: Exception) {
            "XDH"
        }

        private fun generateX25519(): Pair<PrivateKey, ByteArray> {
            val algo = x25519Algo()
            val kp = KeyPairGenerator.getInstance(algo).generateKeyPair()
            val enc = kp.public.encoded
            val rawPub = enc.copyOfRange(enc.size - DH_LEN, enc.size)
            return kp.private to rawPub
        }

        private fun x25519Dh(priv: PrivateKey, peerRawPub: ByteArray): ByteArray {
            if (peerRawPub.size != DH_LEN) throw NoiseProtocolException("bad peer pub len")
            val algo = x25519Algo()
            val kf = KeyFactory.getInstance(algo)
            val pubKey = kf.generatePublic(X509EncodedKeySpec(X509_PREFIX + peerRawPub))
            val ka = KeyAgreement.getInstance(algo)
            ka.init(priv)
            ka.doPhase(pubKey, true)
            val shared = ka.generateSecret()
            if (shared.all { it == 0.toByte() }) throw NoiseProtocolException("all-zero DH")
            return shared
        }
    }

    private var ck = ByteArray(32)
    private var h = ByteArray(32)
    private var cipher = NoiseCipherState()
    private var ePriv: PrivateKey? = null
    private var ePub: ByteArray? = null
    private var sPriv: PrivateKey? = null
    private var sPub: ByteArray? = null
    private var re: ByteArray? = null
    private var rs: ByteArray? = null

    fun initialize() {
        val padded = ByteArray(32)
        System.arraycopy(PROTOCOL_NAME, 0, padded, 0, PROTOCOL_NAME.size)
        h = padded
        ck = h.copyOf()
        mixHash(ByteArray(0))
    }

    fun writeMessage1(): ByteArray {
        val (ep, epub) = generateX25519()
        ePriv = ep
        ePub = epub
        mixHash(epub)
        encryptAndHash(ByteArray(0))
        return epub
    }

    fun readMessage2(msg: ByteArray): ByteArray {
        if (msg.size < MIN_MSG2_LEN) throw NoiseProtocolException("msg2 too short: ${msg.size}")
        var off = 0
        re = msg.copyOfRange(off, off + DH_LEN)
        mixHash(re!!)
        off += DH_LEN

        val ee = x25519Dh(ePriv!!, re!!)
        mixKey(ee)

        rs = decryptAndHash(msg.copyOfRange(off, off + DH_LEN + TAG_LEN))
        off += DH_LEN + TAG_LEN

        val es = x25519Dh(ePriv!!, rs!!)
        mixKey(es)

        return decryptAndHash(msg.copyOfRange(off, msg.size))
    }

    fun writeMessage3(): ByteArray {
        val (sp, spub) = generateX25519()
        sPriv = sp
        sPub = spub
        val encS = encryptAndHash(spub)
        val se = x25519Dh(sp, re!!)
        mixKey(se)
        val encPayload = encryptAndHash(ByteArray(0))
        return encS + encPayload
    }

    fun split(): Pair<NoiseCipherState, NoiseCipherState> {
        val (k1, k2) = hkdf2(ck, ByteArray(0))
        val c1 = NoiseCipherState().apply { initializeKey(k1) }
        val c2 = NoiseCipherState().apply { initializeKey(k2) }
        return c1 to c2
    }

    private fun mixHash(data: ByteArray) {
        h = MessageDigest.getInstance("SHA-256").digest(h + data)
    }

    private fun mixKey(ikm: ByteArray) {
        val (newCk, tempK) = hkdf2(ck, ikm)
        ck = newCk
        cipher = NoiseCipherState().apply { initializeKey(tempK) }
    }

    private fun encryptAndHash(pt: ByteArray): ByteArray {
        val ct = cipher.encryptWithAd(h, pt)
        mixHash(ct)
        return ct
    }

    private fun decryptAndHash(ct: ByteArray): ByteArray {
        val pt = cipher.decryptWithAd(h, ct)
        mixHash(ct)
        return pt
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(key, "HmacSHA256"))
        }.doFinal(data)

    private fun hkdf2(chainingKey: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
        val temp = hmac(chainingKey, ikm)
        val o1 = hmac(temp, byteArrayOf(1))
        val o2 = hmac(temp, o1 + byteArrayOf(2))
        return o1 to o2
    }
}

/* ---- Minimal Protobuf Wire Codec for NoiseTransportFrame + ServiceEnvelope ---- */

object NoiseProto {
    const val SERVICE_DAEMON = 0
    const val SERVICE_GADGET = 6

    private const val MAX_CHUNK_PAYLOAD = 65489

    data class Frame(val chunkId: Long, val chunkIndex: Int, val totalChunks: Int, val payload: ByteArray)
    data class Header(val key: String, val value: String)
    data class AppRequest(
        val verb: String,
        val path: String,
        val headers: List<Header> = emptyList(),
        val body: ByteArray = ByteArray(0),
        val endBody: Boolean = true,
    )
    data class AppResponse(
        val status: Int = 0,
        val headers: List<Header> = emptyList(),
        val body: ByteArray = ByteArray(0),
        val endBody: Boolean = false,
    )
    data class BodyChunk(val data: ByteArray = ByteArray(0), val endBody: Boolean = false)
    data class Reset(val code: Int = 0, val reason: String = "")

    data class ServiceFrame(
        val streamId: Long = 0,
        val request: AppRequest? = null,
        val response: AppResponse? = null,
        val bodyChunk: BodyChunk? = null,
        val reset: Reset? = null,
    )

    private fun writeVarint(out: ByteArrayOutputStream, vIn: Long) {
        var v = vIn
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
    }

    private fun writeTag(out: ByteArrayOutputStream, field: Int, wire: Int) {
        writeVarint(out, ((field shl 3) or wire).toLong())
    }

    private fun writeBytesField(out: ByteArrayOutputStream, field: Int, data: ByteArray) {
        if (data.isEmpty()) return
        writeTag(out, field, 2)
        writeVarint(out, data.size.toLong())
        out.write(data)
    }

    private fun writeStringField(out: ByteArrayOutputStream, field: Int, s: String) {
        if (s.isEmpty()) return
        writeBytesField(out, field, s.toByteArray(Charsets.UTF_8))
    }

    private fun readVarint(buf: ByteArray, pos: IntArray): Long {
        var res = 0L
        var shift = 0
        while (pos[0] < buf.size) {
            val b = buf[pos[0]++].toInt() and 0xFF
            res = res or ((b.toLong() and 0x7FL) shl shift)
            if ((b and 0x80) == 0) return res
            shift += 7
        }
        throw NoiseProtocolException("truncated varint")
    }

    private fun readDelimited(buf: ByteArray, pos: IntArray): ByteArray {
        val len = readVarint(buf, pos).toInt()
        if (len < 0 || pos[0] + len > buf.size) throw NoiseProtocolException("bad delimited len $len")
        val out = buf.copyOfRange(pos[0], pos[0] + len)
        pos[0] += len
        return out
    }

    private fun skipField(buf: ByteArray, pos: IntArray, wire: Int) {
        when (wire) {
            0 -> readVarint(buf, pos)
            1 -> pos[0] += 8
            2 -> {
                val len = readVarint(buf, pos).toInt()
                pos[0] += len
            }
            5 -> pos[0] += 4
            else -> throw NoiseProtocolException("unsupported wire $wire")
        }
    }

    fun encodeServiceRequest(service: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (service != 0) {
            writeTag(out, 1, 0)
            writeVarint(out, service.toLong())
        }
        writeBytesField(out, 2, payload)
        return out.toByteArray()
    }

    fun decodeServiceResponsePayload(buf: ByteArray): ByteArray {
        val pos = intArrayOf(0)
        var payload = ByteArray(0)
        while (pos[0] < buf.size) {
            val key = readVarint(buf, pos).toInt()
            val fn = key ushr 3
            val wt = key and 7
            if (fn == 1 && wt == 2) payload = readDelimited(buf, pos)
            else skipField(buf, pos, wt)
        }
        return payload
    }

    fun encodeServiceFrame(sf: ServiceFrame): ByteArray {
        val out = ByteArrayOutputStream()
        if (sf.streamId != 0L) {
            writeTag(out, 1, 0)
            writeVarint(out, sf.streamId)
        }
        sf.request?.let { req ->
            val r = ByteArrayOutputStream()
            writeStringField(r, 1, req.verb)
            writeStringField(r, 2, req.path)
            for (h in req.headers) {
                val ho = ByteArrayOutputStream()
                writeStringField(ho, 1, h.key)
                writeStringField(ho, 2, h.value)
                writeBytesField(r, 3, ho.toByteArray())
            }
            writeBytesField(r, 4, req.body)
            if (req.endBody) {
                writeTag(r, 5, 0)
                writeVarint(r, 1L)
            }
            writeBytesField(out, 2, r.toByteArray())
        }
        sf.bodyChunk?.let { bc ->
            val b = ByteArrayOutputStream()
            writeBytesField(b, 1, bc.data)
            if (bc.endBody) {
                writeTag(b, 2, 0)
                writeVarint(b, 1L)
            }
            writeBytesField(out, 4, b.toByteArray())
        }
        return out.toByteArray()
    }

    fun decodeServiceFrame(buf: ByteArray): ServiceFrame {
        val pos = intArrayOf(0)
        var streamId = 0L
        var resp: AppResponse? = null
        var chunk: BodyChunk? = null
        var rst: Reset? = null
        while (pos[0] < buf.size) {
            val key = readVarint(buf, pos).toInt()
            val fn = key ushr 3
            val wt = key and 7
            when (fn) {
                1 -> streamId = readVarint(buf, pos)
                3 -> resp = decodeAppResponse(readDelimited(buf, pos))
                4 -> chunk = decodeBodyChunk(readDelimited(buf, pos))
                5 -> rst = decodeReset(readDelimited(buf, pos))
                else -> skipField(buf, pos, wt)
            }
        }
        return ServiceFrame(streamId = streamId, response = resp, bodyChunk = chunk, reset = rst)
    }

    private fun decodeAppResponse(buf: ByteArray): AppResponse {
        val pos = intArrayOf(0)
        var status = 0
        var body = ByteArray(0)
        var endBody = false
        while (pos[0] < buf.size) {
            val key = readVarint(buf, pos).toInt()
            val fn = key ushr 3
            val wt = key and 7
            when (fn) {
                1 -> status = readVarint(buf, pos).toInt()
                3 -> body = readDelimited(buf, pos)
                4 -> endBody = readVarint(buf, pos) != 0L
                else -> skipField(buf, pos, wt)
            }
        }
        return AppResponse(status = status, body = body, endBody = endBody)
    }

    private fun decodeBodyChunk(buf: ByteArray): BodyChunk {
        val pos = intArrayOf(0)
        var data = ByteArray(0)
        var endBody = false
        while (pos[0] < buf.size) {
            val key = readVarint(buf, pos).toInt()
            val fn = key ushr 3
            val wt = key and 7
            when (fn) {
                1 -> data = readDelimited(buf, pos)
                2 -> endBody = readVarint(buf, pos) != 0L
                else -> skipField(buf, pos, wt)
            }
        }
        return BodyChunk(data = data, endBody = endBody)
    }

    private fun decodeReset(buf: ByteArray): Reset {
        val pos = intArrayOf(0)
        var code = 0
        var reason = ""
        while (pos[0] < buf.size) {
            val key = readVarint(buf, pos).toInt()
            val fn = key ushr 3
            val wt = key and 7
            when (fn) {
                1 -> code = readVarint(buf, pos).toInt()
                2 -> reason = readDelimited(buf, pos).toString(Charsets.UTF_8)
                else -> skipField(buf, pos, wt)
            }
        }
        return Reset(code = code, reason = reason)
    }

    fun encodeNoiseFrames(data: ByteArray, rng: SecureRandom): List<ByteArray> {
        val chunkId = rng.nextLong()
        val total = ((data.size + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD).coerceAtLeast(1)
        val list = ArrayList<ByteArray>(total)
        for (i in 0 until total) {
            val start = i * MAX_CHUNK_PAYLOAD
            val end = minOf(start + MAX_CHUNK_PAYLOAD, data.size)
            val frag = if (start < end) data.copyOfRange(start, end) else ByteArray(0)
            val out = ByteArrayOutputStream()
            if (chunkId != 0L) { writeTag(out, 1, 0); writeVarint(out, chunkId) }
            if (i != 0) { writeTag(out, 2, 0); writeVarint(out, i.toLong()) }
            writeTag(out, 3, 0); writeVarint(out, total.toLong())
            writeBytesField(out, 4, frag)
            list.add(out.toByteArray())
        }
        return list
    }

    fun decodeNoiseFrame(buf: ByteArray): Frame {
        val pos = intArrayOf(0)
        var chunkId = 0L
        var idx = 0
        var total = 1
        var payload = ByteArray(0)
        while (pos[0] < buf.size) {
            val key = readVarint(buf, pos).toInt()
            val fn = key ushr 3
            val wt = key and 7
            when (fn) {
                1 -> chunkId = readVarint(buf, pos)
                2 -> idx = readVarint(buf, pos).toInt()
                3 -> total = readVarint(buf, pos).toInt()
                4 -> payload = readDelimited(buf, pos)
                else -> skipField(buf, pos, wt)
            }
        }
        return Frame(chunkId, idx, total, payload)
    }
}

class NoiseTransport(
    private val send: NoiseCipherState,
    private val recv: NoiseCipherState,
) {
    private val rng = SecureRandom()
    private val nextStream = AtomicInteger(1)
    private val assemblies = HashMap<Long, Array<ByteArray?>>()

    fun nextStreamId(): Long = nextStream.getAndIncrement().toLong()

    fun encryptServiceFrame(service: Int, sf: NoiseProto.ServiceFrame): List<ByteArray> {
        val sfBytes = NoiseProto.encodeServiceFrame(sf)
        val env = NoiseProto.encodeServiceRequest(service, sfBytes)
        val frames = NoiseProto.encodeNoiseFrames(env, rng)
        return frames.map { send.encryptWithAd(ByteArray(0), it) }
    }

    fun decryptServiceFrame(cipherBytes: ByteArray): NoiseProto.ServiceFrame? {
        val pt = recv.decryptWithAd(ByteArray(0), cipherBytes)
        val nf = try {
            NoiseProto.decodeNoiseFrame(pt)
        } catch (e: Exception) {
            throw NoiseProtocolException("nf(${pt.take(24).joinToString("") { "%02x".format(it) }}): ${e.message}", e)
        }
        val assembled: ByteArray = if (nf.totalChunks <= 1) {
            nf.payload
        } else {
            val arr = assemblies.getOrPut(nf.chunkId) { arrayOfNulls(nf.totalChunks) }
            if (nf.chunkIndex !in arr.indices) return null
            arr[nf.chunkIndex] = nf.payload
            if (arr.any { it == null }) return null
            assemblies.remove(nf.chunkId)
            val out = ByteArrayOutputStream()
            arr.forEach { out.write(it!!) }
            out.toByteArray()
        }
        val payload = try {
            NoiseProto.decodeServiceResponsePayload(assembled)
        } catch (e: Exception) {
            throw NoiseProtocolException("sr(${assembled.take(24).joinToString("") { "%02x".format(it) }}): ${e.message}", e)
        }
        return try {
            NoiseProto.decodeServiceFrame(payload)
        } catch (e: Exception) {
            throw NoiseProtocolException("sf(${payload.take(24).joinToString("") { "%02x".format(it) }}): ${e.message}", e)
        }
    }
}
