package com.freezer.mobile.core

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-GCM encryption for the bearer token using an AndroidKeystore key.
 *
 * Tokens are only ever written through [encrypt]; the plaintext never reaches
 * DataStore. The IV is prefixed to the ciphertext so each write is independent.
 *
 * The keystore is opened **lazily**. `KeyStore.getInstance("AndroidKeyStore")` can
 * throw on devices whose keystore is still initialising (and on some emulators),
 * and this object is constructed from `Application.onCreate`, so doing the work in
 * the constructor took the whole process down before any UI existed.
 */
class SecureStore(private val alias: String = DEFAULT_ALIAS) {

    private val keyStore: KeyStore? by lazy {
        runCatching { KeyStore.getInstance(PROVIDER).apply { load(null) } }.getOrNull()
    }

    private fun secretKey(): SecretKey? {
        val store = keyStore ?: return null
        runCatching {
            (store.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    /**
     * Encrypts [plainText]; returns "" when the keystore is unavailable.
     *
     * Failing to encrypt must not crash the app: the caller then simply has no
     * stored token and the user logs in again, which is a recoverable state.
     */
    fun encrypt(plainText: String): String {
        if (plainText.isEmpty()) return ""
        val key = runCatching { secretKey() }.getOrNull() ?: return ""
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val cipherText = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
            val packed = ByteArray(iv.size + cipherText.size)
            iv.copyInto(packed)
            cipherText.copyInto(packed, iv.size)
            Base64.encodeToString(packed, Base64.NO_WRAP)
        }.getOrDefault("")
    }

    /** Decrypts a stored token; returns "" when it cannot be read. */
    fun decrypt(packed: String): String {
        if (packed.isEmpty()) return ""
        val key = runCatching { secretKey() }.getOrNull() ?: return ""
        return runCatching {
            val bytes = Base64.decode(packed, Base64.NO_WRAP)
            if (bytes.size <= GCM_IV_BYTES) return ""
            val iv = bytes.copyOfRange(0, GCM_IV_BYTES)
            val cipherText = bytes.copyOfRange(GCM_IV_BYTES, bytes.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(cipherText), Charsets.UTF_8)
        }.getOrDefault("")
    }

    /** Drops the keystore key, which makes every stored token unreadable. */
    fun clear() {
        runCatching {
            val store = keyStore ?: return
            if (store.containsAlias(alias)) store.deleteEntry(alias)
        }
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val DEFAULT_ALIAS = "freezer_token_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}
