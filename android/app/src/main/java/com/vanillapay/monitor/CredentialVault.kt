package com.vanillapay.monitor

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.vault by preferencesDataStore("monitor_vault")
private val entry = stringPreferencesKey("sealed_credential")
private const val alias = "vanillapay-monitor-credentials-v1"

internal data class StoredCredential(
    val session: Credential,
    val calibration: ClockCalibration? = null,
    val bootCount: Int? = null,
) {
    fun restoreCalibration(now: ClockAnchor, currentBoot: Int?): ClockCalibration? {
        val saved = calibration ?: return session.offsetMillis.takeIf { it != 0L }?.let { ClockCalibration(it, now) }
        return saved.takeIf {
            currentBoot != null && bootCount == currentBoot &&
                now.elapsed >= it.anchor.elapsed && it.anchor.sameClock(now)
        }
    }
}

internal fun decodeCredential(json: JSONObject): StoredCredential {
    val base = json.getString("base")
    require(siteUrl(base) != null)
    val legacy = !json.has("offset_wall") && !json.has("offset_elapsed") && !json.has("offset_boot")
    val offset = json.getLong("offset")
    val session = Credential(base, json.getString("id"), json.getString("token"), json.getString("name"),
        json.getLong("bound_at"), json.getInt("interval"), if (legacy) offset else 0, json.getBoolean("started"))
    if (legacy) return StoredCredential(session)
    val wall = json.optLong("offset_wall", Long.MIN_VALUE)
    val elapsed = json.optLong("offset_elapsed", -1)
    val calibration = if (wall != Long.MIN_VALUE && elapsed >= 0) ClockCalibration(offset, ClockAnchor(wall, elapsed)) else null
    return StoredCredential(session, calibration, json.optInt("offset_boot", -1).takeIf { it >= 0 })
}

internal fun encodeCredential(session: Credential, calibration: ClockCalibration?, bootCount: Int?): JSONObject =
    JSONObject().put("base", session.base).put("id", session.deviceId).put("token", session.token)
        .put("name", session.deviceName).put("bound_at", session.boundAt).put("interval", session.interval)
        .put("offset", calibration?.offsetMillis ?: 0).put("started", session.started).apply {
            if (calibration != null) {
                put("offset_wall", calibration.anchor.wall)
                put("offset_elapsed", calibration.anchor.elapsed)
                bootCount?.let { put("offset_boot", it) }
            }
        }

internal class CredentialVault(private val context: Context, private val key: (Boolean) -> SecretKey = ::androidKey) {
    suspend fun load(): StoredCredential? {
        val encoded = context.vault.data.first()[entry] ?: return null
        return try {
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, data.copyOfRange(0, 12)))
            decodeCredential(JSONObject(String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)))
        } catch (_: java.security.GeneralSecurityException) {
            clear()
            null
        } catch (_: org.json.JSONException) {
            clear()
            null
        } catch (_: IllegalArgumentException) {
            clear()
            null
        }
    }

    suspend fun save(session: Credential, calibration: ClockCalibration?, bootCount: Int?) {
        val plain = encodeCredential(session, calibration, bootCount).toString()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        val sealed = Base64.encodeToString(cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        context.vault.edit { it[entry] = sealed }
    }

    suspend fun clear() {
        context.vault.edit { it.remove(entry) }
    }

}

private fun androidKey(create: Boolean): SecretKey {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(alias, null) as? SecretKey)?.let { return it }
    if (!create) throw java.security.InvalidKeyException("Credential key is unavailable")
    val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setKeySize(256)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .build()
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(spec)
        generateKey()
    }
}
