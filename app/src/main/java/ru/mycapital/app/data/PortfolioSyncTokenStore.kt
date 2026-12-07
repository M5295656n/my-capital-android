package ru.mycapital.app.data

import android.content.Context
import android.util.Base64
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores the upload credential only as AES-GCM ciphertext protected by Android Keystore. */
internal object PortfolioSyncTokenStore {
    private const val PREFS = "portfolio_sync_secure"
    private const val TOKEN_KEY = "upload_token_ciphertext"
    private const val ENABLED_KEY = "sync_enabled"
    private const val LAST_SUCCESS_KEY = "last_success_at"
    private const val KEY_ALIAS = "mycapital_portfolio_sync_upload_v1"

    fun saveToken(context: Context, token: String) {
        require(token.matches(Regex("^[a-f0-9]{64}$")))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        prefs(context).edit()
            .putString(TOKEN_KEY, Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP))
            .putBoolean(ENABLED_KEY, true)
            .apply()
    }

    fun readToken(context: Context): String? = runCatching {
        val encoded = prefs(context).getString(TOKEN_KEY, null) ?: return null
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        require(combined.size > 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            getOrCreateSecretKey(),
            GCMParameterSpec(128, combined.copyOfRange(0, 12))
        )
        cipher.doFinal(combined.copyOfRange(12, combined.size)).toString(Charsets.UTF_8)
    }.getOrNull()

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(ENABLED_KEY, false) && readToken(context) != null

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(ENABLED_KEY, enabled).apply()
    }

    fun lastSuccessAt(context: Context): Long =
        prefs(context).getLong(LAST_SUCCESS_KEY, 0L)

    fun setLastSuccessAt(context: Context, timestamp: Long) {
        prefs(context).edit().putLong(LAST_SUCCESS_KEY, timestamp).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(TOKEN_KEY).remove(ENABLED_KEY).remove(LAST_SUCCESS_KEY).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }
}
