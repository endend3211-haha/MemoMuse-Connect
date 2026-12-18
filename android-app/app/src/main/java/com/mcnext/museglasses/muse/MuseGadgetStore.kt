package com.mcnext.museglasses.muse

import android.content.Context
import org.json.JSONObject
import java.security.SecureRandom

data class MuseCredentials(
    val accessToken: String,
    val refreshToken: String,
    val nodeId: String,
    val deviceId: String,
    val username: String,
    val apiUrlV2: String,
    val noiseHost: String,
    val preferredVmId: String,
)

/**
 * Persists Muse Gadget identity (deviceId, mac, sdkToken) and provisioned
 * VM credentials (accessToken, refreshToken, nodeId) in SharedPreferences.
 */
object MuseGadgetStore {
    private const val PREF_NAME = "muse_gadget"
    private const val DEFAULT_SDK_TOKEN = ""

    private fun prefs(c: Context) = c.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun macAddress(c: Context): String {
        val p = prefs(c)
        val existing = p.getString("mac", null)
        if (!existing.isNullOrBlank() && Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$").matches(existing)) {
            return existing
        }
        val b = ByteArray(6).also { SecureRandom().nextBytes(it) }
        b[0] = ((b[0].toInt() and 0xFC) or 0x02).toByte() // locally administered unicast
        val mac = b.joinToString(":") { "%02x".format(it) }
        p.edit().putString("mac", mac).apply()
        return mac
    }

    private fun macSuffix(c: Context): String = macAddress(c).replace(":", "").takeLast(6)

    fun deviceId(c: Context): String = "hatch-link:${macAddress(c)}"

    fun nodeId(c: Context): String {
        val stored = prefs(c).getString("node_id", null)
        if (!stored.isNullOrBlank() && stored.startsWith("gadget-")) return stored
        return "gadget-${macSuffix(c)}"
    }

    fun bleDisplayName(c: Context): String = "MuseGadget${macSuffix(c).uppercase()}"

    fun sdkToken(c: Context): String =
        prefs(c).getString("sdk_token", DEFAULT_SDK_TOKEN).orEmpty().ifBlank { DEFAULT_SDK_TOKEN }

    fun setSdkToken(c: Context, token: String) {
        prefs(c).edit().putString("sdk_token", token.trim()).apply()
    }

    fun ttsEnabled(c: Context): Boolean = prefs(c).getBoolean("tts_enabled", true)

    fun setTtsEnabled(c: Context, enabled: Boolean) {
        prefs(c).edit().putBoolean("tts_enabled", enabled).apply()
    }

    fun saveProvisioned(c: Context, creds: MuseCredentials) {
        prefs(c).edit()
            .putString("access_token", creds.accessToken)
            .putString("refresh_token", creds.refreshToken)
            .putString("node_id", creds.nodeId)
            .putString("username", creds.username)
            .putString("api_url_v2", creds.apiUrlV2)
            .putString("noise_host", creds.noiseHost)
            .putString("preferred_vm_id", creds.preferredVmId)
            .apply()
    }

    fun updateTokens(c: Context, accessToken: String, refreshToken: String) {
        prefs(c).edit()
            .putString("access_token", accessToken)
            .putString("refresh_token", refreshToken)
            .apply()
    }

    fun load(c: Context): MuseCredentials? {
        val p = prefs(c)
        val access = p.getString("access_token", null) ?: return null
        val refresh = p.getString("refresh_token", null) ?: return null
        val node = p.getString("node_id", null) ?: return null
        if (access.isBlank() || refresh.isBlank() || node.isBlank()) return null
        return MuseCredentials(
            accessToken = access,
            refreshToken = refresh,
            nodeId = node,
            deviceId = deviceId(c),
            username = p.getString("username", "").orEmpty(),
            apiUrlV2 = p.getString("api_url_v2", "https://api.muse.ai").orEmpty().ifBlank { "https://api.muse.ai" },
            noiseHost = p.getString("noise_host", "hatch.metaaivm.com").orEmpty().ifBlank { "hatch.metaaivm.com" },
            preferredVmId = p.getString("preferred_vm_id", "").orEmpty(),
        )
    }

    fun isPaired(c: Context): Boolean = load(c) != null

    fun clearPairing(c: Context) {
        prefs(c).edit()
            .remove("access_token")
            .remove("refresh_token")
            .remove("node_id")
            .remove("username")
            .remove("preferred_vm_id")
            .apply()
    }

    fun exportJson(c: Context): String {
        val p = prefs(c)
        return JSONObject().apply {
            put("device_id", deviceId(c))
            put("mac", macAddress(c))
            put("sdk_token", sdkToken(c))
            put("access_token", p.getString("access_token", ""))
            put("refresh_token", p.getString("refresh_token", ""))
            put("node_id", p.getString("node_id", ""))
            put("username", p.getString("username", ""))
            put("api_url_v2", p.getString("api_url_v2", "https://api.muse.ai"))
            put("noise_host", p.getString("noise_host", "hatch.metaaivm.com"))
            put("preferred_vm_id", p.getString("preferred_vm_id", ""))
        }.toString()
    }

    fun importJson(c: Context, raw: String): Boolean {
        return try {
            val j = JSONObject(raw.trim())
            val access = j.optString("access_token", "")
            val refresh = j.optString("refresh_token", "")
            val node = j.optString("node_id", "")
            if (access.isBlank() || refresh.isBlank() || node.isBlank()) return false
            val editor = prefs(c).edit()
            j.optString("device_id", "").takeIf { it.isNotBlank() }?.let { editor.putString("device_id", it) }
            j.optString("mac", "").takeIf { it.isNotBlank() }?.let { editor.putString("mac", it) }
            j.optString("sdk_token", "").takeIf { it.isNotBlank() }?.let { editor.putString("sdk_token", it) }
            editor.putString("access_token", access)
            editor.putString("refresh_token", refresh)
            editor.putString("node_id", node)
            editor.putString("username", j.optString("username", ""))
            j.optString("api_url_v2", "").takeIf { it.isNotBlank() }?.let { editor.putString("api_url_v2", it) }
            j.optString("noise_host", "").takeIf { it.isNotBlank() }?.let { editor.putString("noise_host", it) }
            editor.putString("preferred_vm_id", j.optString("preferred_vm_id", ""))
            editor.apply()
            true
        } catch (_: Exception) {
            false
        }
    }
}
