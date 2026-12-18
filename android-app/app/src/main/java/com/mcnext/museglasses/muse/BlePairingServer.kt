package com.mcnext.museglasses.muse

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelUuid
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Muse Link BLE Pairing v5 GATT Peripheral for registering this Android phone
 * once with the official Muse app (on a helper device / watch).
 */
@SuppressLint("MissingPermission")
class BlePairingServer(
    private val context: Context,
    private val onStatus: (String) -> Unit,
    private val onPaired: (MuseCredentials) -> Unit,
) {
    companion object {
        private const val TAG = "BlePairingServer"
        val SVC_UUID: UUID = UUID.fromString("7fdd3d1c-38ea-46cf-8b46-314ecf5f240c")
        val RX_UUID: UUID = UUID.fromString("4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01")
        val TX_UUID: UUID = UUID.fromString("d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val CHUNK_MAGIC = 0xFE.toByte()
        private const val HEADER_BYTES = 3
        private const val MAX_PACKET_BYTES = 160
        private const val MAX_MESSAGE_BYTES = 8192

        private val SENSITIVE_ACTIONS = setOf(
            "provision", "provision_v2", "wifi_scan", "ota", "device.ota",
            "unpair", "set_wifi", "set_auth",
        )
        private val PLAINTEXT_STATUSES = setOf(
            "error_encryption_required",
            "error_pairing_invalid_hello",
            "error_pairing_unavailable",
            "error_pairing_decrypt",
        )
    }

    private val btManager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = btManager?.adapter
    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null
    private var txChar: BluetoothGattCharacteristic? = null

    private var connectedDevice: BluetoothDevice? = null
    private var currentMtu = 23
    private var notifyLatch: CountDownLatch? = null
    private var prevBtName: String? = null

    private val worker = Executors.newSingleThreadExecutor()
    private val txLock = Any()
    private val stateLock = Any()
    private var plaintextBlocked = false
    private var provisioning = false

    private val rxBuf = ByteArrayOutputStream()
    private var rxTotal = 0
    private var rxNext = 0

    private lateinit var session: PairingSession

    private val advCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            val name = MuseGadgetStore.bleDisplayName(context)
            Log.i(TAG, "BLE advertising started as $name")
            onStatus("페어링 대기 중: $name")
        }

        override fun onStartFailure(errorCode: Int) {
            Log.e(TAG, "BLE advertising failed: $errorCode")
            onStatus("BLE 광고 실패 (code=$errorCode)")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "BLE client connected: ${device.address}")
                connectedDevice = device
                currentMtu = 23
                resetRx()
                synchronized(stateLock) { plaintextBlocked = false }
                session.reset()
                onStatus("Muse 앱 연결됨 (${device.address})")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.i(TAG, "BLE client disconnected")
                if (connectedDevice?.address == device.address) {
                    connectedDevice = null
                }
                resetRx()
                synchronized(stateLock) { plaintextBlocked = false }
                session.reset()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            currentMtu = mtu
            Log.i(TAG, "MTU updated: $mtu")
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            if (characteristic.uuid == RX_UUID && value != null) {
                feedPacket(value)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            notifyLatch?.countDown()
        }
    }

    fun start(): Boolean {
        val ad = adapter ?: return false
        if (!ad.isEnabled) {
            onStatus("블루투스를 켜주세요")
            return false
        }
        advertiser = ad.bluetoothLeAdvertiser
        if (advertiser == null) {
            onStatus("이 기기는 BLE Peripheral 광고를 지원하지 않습니다")
            return false
        }

        val nodeId = MuseGadgetStore.nodeId(context)
        val deviceId = MuseGadgetStore.deviceId(context)
        session = PairingSession(
            nodeId = nodeId,
            deviceId = deviceId,
            mac = MuseGadgetStore.macAddress(context),
            firmwareVersion = "1.0.0",
            sdkToken = MuseGadgetStore.sdkToken(context),
        )

        prevBtName = ad.name
        try {
            ad.name = MuseGadgetStore.bleDisplayName(context)
        } catch (_: Exception) {
        }

        val server = btManager?.openGattServer(context, gattCallback) ?: return false
        gattServer = server

        val svc = BluetoothGattService(SVC_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val rx = BluetoothGattCharacteristic(
            RX_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val tx = BluetoothGattCharacteristic(
            TX_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        val cccd = BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )
        tx.addDescriptor(cccd)
        txChar = tx
        svc.addCharacteristic(rx)
        svc.addCharacteristic(tx)
        server.addService(svc)

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SVC_UUID))
            .setIncludeDeviceName(false)
            .build()
        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        advertiser?.startAdvertising(settings, data, scanResp, advCallback)
        return true
    }

    fun stop() {
        try {
            advertiser?.stopAdvertising(advCallback)
        } catch (_: Exception) {
        }
        try {
            gattServer?.close()
        } catch (_: Exception) {
        }
        gattServer = null
        advertiser = null
        connectedDevice = null
        prevBtName?.let {
            try {
                adapter?.name = it
            } catch (_: Exception) {
            }
        }
        onStatus("BLE 페어링 중지됨")
    }

    private fun resetRx() {
        rxBuf.reset()
        rxTotal = 0
        rxNext = 0
    }

    private fun feedPacket(packet: ByteArray) {
        val complete: ByteArray? = if (packet.size < HEADER_BYTES || packet[0] != CHUNK_MAGIC) {
            packet
        } else {
            val idx = packet[1].toInt() and 0xFF
            val total = packet[2].toInt() and 0xFF
            if (total == 0) {
                resetRx()
                null
            } else {
                if (idx == 0 || total != rxTotal) {
                    resetRx()
                    rxTotal = total
                }
                if (idx != rxNext || idx >= rxTotal) {
                    resetRx()
                    null
                } else {
                    val fragLen = packet.size - HEADER_BYTES
                    if (rxBuf.size() + fragLen > MAX_MESSAGE_BYTES) {
                        resetRx()
                        null
                    } else {
                        rxBuf.write(packet, HEADER_BYTES, fragLen)
                        rxNext = idx + 1
                        if (rxNext < rxTotal) null else rxBuf.toByteArray().also { resetRx() }
                    }
                }
            }
        }

        if (complete != null) {
            worker.execute { handleMessage(complete, decrypted = false) }
        }
    }

    private fun handleMessage(raw: ByteArray, decrypted: Boolean) {
        val cmd = try {
            JSONObject(raw.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            sendStatus("error_invalid_command")
            return
        }
        val action = cmd.optString("action", "")
        Log.i(TAG, "RX action=$action decrypted=$decrypted raw=${raw.toString(Charsets.UTF_8).take(300)}")

        val blocked = synchronized(stateLock) { plaintextBlocked }

        when {
            !decrypted && action == "pairing_client_hello" -> handleHello(cmd)
            !decrypted && action == "pairing_encrypted" -> handleRecord(cmd)
            action == "get_device_info" -> {
                val info = buildDeviceInfo()
                Log.i(TAG, "TX device_info=$info")
                sendJson(info)
            }
            !decrypted && blocked -> Log.w(TAG, "plaintext ignored: $action")
            !decrypted && action in SENSITIVE_ACTIONS -> sendStatus("error_encryption_required")
            decrypted && action == "pairing_client_finished" -> handleClientFinished(cmd)
            decrypted && action in SENSITIVE_ACTIONS && !session.confirmed -> sendStatus("error_pairing_confirm_required")
            decrypted && action == "wifi_scan" -> handleWifiScan()
            decrypted && action == "provision_v2" -> handleProvision(cmd)
            else -> sendStatus("error_unknown_action")
        }
    }

    private fun buildDeviceInfo(): JSONObject {
        val nodeId = MuseGadgetStore.nodeId(context)
        return JSONObject().apply {
            put("type", "device_info")
            put("node_id", nodeId)
            put("version", "1.0.0")
            session.deviceInfoFields().forEach { (k, v) -> put(k, v) }
            put("build_sha", "")
            put("network_ready", isOnline())
        }
    }

    private fun handleHello(cmd: JSONObject) {
        try {
            val ready = session.handleHello(cmd)
            synchronized(stateLock) { plaintextBlocked = true }
            Log.i(TAG, "TX pairing_ready len=${ready.toString().length} json=$ready")
            sendJson(ready)
            onStatus("핸드셰이크 진행 중...")
        } catch (e: PairingException) {
            Log.w(TAG, "handleHello failed: ${e.status}")
            sendStatus(e.status)
        } catch (e: Exception) {
            Log.e(TAG, "handleHello exception", e)
            sendStatus("error_pairing_invalid_hello")
        }
    }

    private fun handleRecord(envelope: JSONObject) {
        try {
            val pt = session.decrypt(envelope)
            handleMessage(pt.toByteArray(Charsets.UTF_8), decrypted = true)
        } catch (e: PairingException) {
            sendStatus(e.status)
        }
    }

    private fun handleClientFinished(cmd: JSONObject) {
        val gen = session.handleClientFinished(cmd)
        if (gen == 0) {
            sendStatus("error_pairing_decrypt")
            return
        }
        sendStatus("pairing_confirmed", gen)
        onStatus("페어링 승인됨! 토큰 수신 대기 중...")
    }

    private fun handleWifiScan() {
        val nets = JSONArray()
        if (isOnline()) {
            nets.put(JSONObject().apply {
                put("ssid", "Android-Network")
                put("rssi", -40)
                put("secure", true)
            })
        }
        sendEncryptedJson(JSONObject().apply {
            put("type", "wifi_scan_result")
            put("networks", nets)
        })
    }

    private fun handleProvision(cmd: JSONObject) {
        val access = cmd.optString("access_token")
        val refresh = cmd.optString("refresh_token")
        val tokenType = cmd.optString("token_type")
        if (!cmd.has("ssid") || !cmd.has("password") || access.isBlank() || refresh.isBlank() || tokenType != "device") {
            sendStatus("error_missing_credentials")
            return
        }
        val apiV2 = cmd.optString("api_url_v2").ifBlank { "https://api.muse.ai" }
        val noiseHost = cmd.optString("noise_host").ifBlank { "hatch.metaaivm.com" }
        val username = cmd.optString("username", "")
        val prefVm = cmd.optString("preferred_vm_id", "")

        val gen: Int
        synchronized(stateLock) {
            if (provisioning) {
                sendStatus("error_operation_in_progress")
                return
            }
            gen = session.markProvisioning()
            if (gen == 0) {
                sendStatus("error_pairing_confirm_required")
                return
            }
            provisioning = true
        }

        try {
            sendStatus("wifi_connecting", gen)
            if (!isOnline()) {
                sendStatus("wifi_failed", gen)
                return
            }
            sendStatus("wifi_connected", gen)

            val creds = MuseCredentials(
                accessToken = access,
                refreshToken = refresh,
                nodeId = MuseGadgetStore.nodeId(context),
                deviceId = MuseGadgetStore.deviceId(context),
                username = username,
                apiUrlV2 = apiV2,
                noiseHost = noiseHost,
                preferredVmId = prefVm,
            )
            if (!session.isCurrentProvisioning(gen)) {
                sendStatus("error_pairing_expired", gen)
                return
            }
            MuseGadgetStore.saveProvisioned(context, creds)
            sendStatus("auth_ok", gen)
            onStatus("등록 완료! (${creds.username.ifBlank { creds.nodeId }})")
            onPaired(creds)
        } finally {
            synchronized(stateLock) { provisioning = false }
        }
    }

    private fun isOnline(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun sendStatus(status: String, gen: Int = 0) {
        Log.i(TAG, "sendStatus status=$status gen=$gen")
        synchronized(txLock) {
            val env = session.encryptStatus(status, gen)
            if (env != null) {
                sendRawLocked(env.toString().toByteArray(Charsets.UTF_8))
                return
            }
            val blocked = synchronized(stateLock) { plaintextBlocked }
            if (gen != 0 || blocked || status !in PLAINTEXT_STATUSES) return
            sendPacketsLocked(listOf(status.toByteArray(Charsets.UTF_8)))
        }
    }

    private fun sendJson(obj: JSONObject) {
        synchronized(txLock) {
            sendRawLocked(obj.toString().toByteArray(Charsets.UTF_8))
        }
    }

    private fun sendEncryptedJson(obj: JSONObject, gen: Int = 0) {
        synchronized(txLock) {
            val env = session.encryptJson(obj.toString(), gen) ?: return
            sendRawLocked(env.toString().toByteArray(Charsets.UTF_8))
        }
    }

    private fun sendRawLocked(data: ByteArray) {
        val notifyMax = minOf(if (currentMtu > 3) currentMtu - 3 else 20, MAX_PACKET_BYTES)
        val usable = (notifyMax - HEADER_BYTES).coerceAtLeast(1)
        val frags = mutableListOf<ByteArray>()
        var off = 0
        while (off < data.size) {
            val end = minOf(off + usable, data.size)
            frags.add(data.copyOfRange(off, end))
            off = end
        }
        if (frags.isEmpty()) frags.add(ByteArray(0))
        val total = frags.size
        val packets = frags.mapIndexed { idx, frag ->
            byteArrayOf(CHUNK_MAGIC, idx.toByte(), total.toByte()) + frag
        }
        sendPacketsLocked(packets)
    }

    private fun sendPacketsLocked(packets: List<ByteArray>) {
        val server = gattServer ?: return
        val dev = connectedDevice ?: return
        val ch = txChar ?: return
        for ((i, pkt) in packets.withIndex()) {
            val latch = CountDownLatch(1)
            notifyLatch = latch
            val rc = server.notifyCharacteristicChanged(dev, ch, false, pkt)
            val sent = latch.await(400, TimeUnit.MILLISECONDS)
            Log.i(TAG, "TX pkt ${i + 1}/${packets.size} len=${pkt.size} rc=$rc ack=$sent")
            Thread.sleep(50)
        }
    }
}
