package com.mdreader.data

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * A signed-in account on one source: who, and the secret that keeps the session alive
 * (Asura's bearer tokens; for the cookie-based sources the cookie jar carries the session
 * and this only remembers who it belongs to and that connecting happened here).
 */
data class SourceAccount(
    val sourceId: String,
    val username: String,
    val secret: String = "",
    val refresh: String = "",
)

/**
 * Connected accounts, encrypted at rest: a Keystore AES-GCM key wraps each account's JSON
 * blob (12-byte IV prepended, base64) in ordinary app-private preferences. Nothing is
 * stored in plaintext, and a keystore failure fails closed — no account reads back.
 */
object AccountStore {

    private const val PREFS = "accounts_secure"
    private const val ALIAS = "the_reader_account_key"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    const val SOURCE_ASURA = "asura"
    const val SOURCE_BATCAVE = "batcave"
    const val SOURCE_FWN = "freewebnovel"

    // Decrypted once per process, then served from memory: screens can read account state
    // during composition (and recompose the moment a login or logout changes it) without
    // a Keystore round-trip on every recomposition.
    private val cache = mutableStateMapOf<String, SourceAccount?>()

    fun load(context: Context, sourceId: String): SourceAccount? {
        if (sourceId !in cache) {
            cache[sourceId] = decrypt(context, sourceId)
        }
        return cache[sourceId]
    }

    private fun decrypt(context: Context, sourceId: String): SourceAccount? {
        val stored = prefs(context).getString(sourceId, null) ?: return null
        return runCatching {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes.copyOfRange(0, IV_BYTES)))
            val json = JSONObject(String(cipher.doFinal(bytes.copyOfRange(IV_BYTES, bytes.size)), Charsets.UTF_8))
            SourceAccount(
                sourceId = sourceId,
                username = json.optString("username"),
                secret = json.optString("secret"),
                refresh = json.optString("refresh"),
            ).takeIf { it.username.isNotEmpty() }
        }.getOrNull()
    }

    fun save(context: Context, account: SourceAccount) {
        runCatching {
            val json = JSONObject()
                .put("username", account.username)
                .put("secret", account.secret)
                .put("refresh", account.refresh)
                .toString()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val encrypted = cipher.iv + cipher.doFinal(json.toByteArray(Charsets.UTF_8))
            prefs(context).edit()
                .putString(account.sourceId, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .apply()
            cache[account.sourceId] = account
        }
    }

    fun clear(context: Context, sourceId: String) {
        prefs(context).edit().remove(sourceId).apply()
        cache[sourceId] = null
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }
}
