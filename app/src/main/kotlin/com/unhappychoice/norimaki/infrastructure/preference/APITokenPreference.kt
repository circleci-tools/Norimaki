package com.unhappychoice.norimaki.infrastructure.preference

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class APITokenPreference internal constructor(
    private val preferences: SharedPreferences,
    loadKey: () -> SecretKey = ::loadOrGenerateKey
) {
    constructor(context: Context) : this(
        context.getSharedPreferences(API_TOKEN_PREFERENCE_NAME, Context.MODE_PRIVATE)
    )

    private val secretKey by lazy(loadKey)

    var token: String
        get() {
            val stored = readStoredToken() ?: return ""
            return try {
                decrypt(stored, secretKey)
            } catch (e: Exception) {
                // Treat an unavailable key or unreadable token as absent so the user can sign in again.
                ""
            }
        }
        set(value) {
            saveToken(encrypt(value, secretKey))
        }

    private fun readStoredToken(): String? = synchronized(preferences) {
        val stored = preferences.getString(TOKEN_KEY, null) ?: return@synchronized null
        if (IV_SEPARATOR in stored) return@synchronized stored

        if (!preferences.edit().remove(TOKEN_KEY).commit()) {
            // A failed commit removes the in-memory entry. Restore it so the next read can retry.
            preferences.edit().putString(TOKEN_KEY, stored).commit()
        }
        null
    }

    private fun saveToken(stored: String) {
        synchronized(preferences) {
            val previous = preferences.getString(TOKEN_KEY, null)
            if (!preferences.edit().putString(TOKEN_KEY, stored).commit()) {
                // A failed commit still updates the in-memory preferences.
                preferences.edit().putString(TOKEN_KEY, previous).commit()
                throw IOException("Could not save the API token")
            }
        }
    }

    private fun encrypt(value: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + IV_SEPARATOR + Base64.encodeToString(ciphertext, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String, key: SecretKey): String {
        val parts = stored.split(IV_SEPARATOR, limit = 2)
        require(parts.size == 2) { "malformed stored token" }
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
        }
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    companion object {
        private fun loadOrGenerateKey(): SecretKey {
            val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
            return (keyStore.getKey(KEY_ALIAS, null) as? SecretKey) ?: generateKey()
        }

        private fun generateKey(): SecretKey {
            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
            keyGenerator.init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            return keyGenerator.generateKey()
        }
    }
}

internal const val API_TOKEN_PREFERENCE_NAME = "access_token"
internal const val TOKEN_KEY = "token"
private const val ANDROID_KEY_STORE = "AndroidKeyStore"
private const val KEY_ALIAS = "circleci_api_token"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val GCM_TAG_LENGTH_BITS = 128
private const val IV_SEPARATOR = ":"
