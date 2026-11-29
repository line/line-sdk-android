package com.linecorp.linesdk.internal.security.encryption

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProperties.PURPOSE_DECRYPT
import android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
import android.security.keystore.KeyProperties.PURPOSE_SIGN
import android.security.keystore.KeyProperties.PURPOSE_VERIFY
import android.util.Log
import java.security.KeyStore
import java.security.MessageDigest
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.IvParameterSpec

/**
 * AES cipher by AndroidKeyStore
 */
class StringAesCipher : StringCipher {
    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(ANDROID_KEY_STORE).also {
            it.load(null)
        }
    }

    override fun initialize(context: Context) {
        synchronized(this) {
            getOrCreateAesKey()
            getOrCreateIntegrityKey()
        }
    }

    override fun encrypt(context: Context, plainText: String): String {
        synchronized(this) {
            try {
                val secretKey = getOrCreateAesKey()

                val cipher = Cipher.getInstance(TRANSFORMATION_FORMAT).apply {
                    init(Cipher.ENCRYPT_MODE, secretKey)
                }
                val encryptedData: ByteArray = cipher.doFinal(plainText.toByteArray())

                return CipherData(
                    encryptedData = encryptedData,
                    initialVector = cipher.iv,
                    hmacValue = calculateHmacValue(getOrCreateIntegrityKey(), encryptedData, cipher.iv)
                ).encodeToBase64String()
            } catch (e: Exception) {
                throw EncryptionException("Failed to encrypt", e)
            }
        }
    }

    override fun decrypt(context: Context, cipherText: String): String {
        synchronized(this) {
            try {
                val cipherData = CipherData.decodeFromBase64String(cipherText)
                cipherData.verifyHmacValue(requireStoredKey(INTEGRITY_KEY_ALIAS))

                val secretKey = requireStoredKey(AES_KEY_ALIAS)
                val ivSpec = IvParameterSpec(cipherData.initialVector)

                return Cipher.getInstance(TRANSFORMATION_FORMAT)
                    .apply { init(Cipher.DECRYPT_MODE, secretKey, ivSpec) }
                    .run { doFinal(cipherData.encryptedData) }
                    .let {
                        String(it)
                    }
            } catch (e: Exception) {
                throw EncryptionException("Failed to decrypt", e)
            }
        }
    }

    private fun getOrCreateAesKey(): SecretKey = storedKey(AES_KEY_ALIAS) ?: createAesKey()

    private fun getOrCreateIntegrityKey(): SecretKey =
        storedKey(INTEGRITY_KEY_ALIAS) ?: createIntegrityKey()

    // A replacement key cannot authenticate or decrypt an existing record.
    private fun requireStoredKey(alias: String): SecretKey =
        storedKey(alias) ?: throw UnrecoverableKeyException("Keystore key unavailable: $alias")

    private fun storedKey(alias: String): SecretKey? = keyStore.getKey(alias, null) as SecretKey?

    /**
     * Create a new AES key in the Android KeyStore. This key will be used for
     * encrypting and decrypting data. The key is generated with a size of 256 bits,
     * using the CBC block mode and PKCS7 padding.
     */
    private fun createAesKey(): SecretKey {
        val keyGenerator = KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
        val keyGenParameterSpec = KeyGenParameterSpec.Builder(
            AES_KEY_ALIAS,
            PURPOSE_ENCRYPT or PURPOSE_DECRYPT
        )
            .setKeySize(KEY_SIZE_IN_BIT)
            .setBlockModes(KeyProperties.BLOCK_MODE_CBC)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_PKCS7)
            .build()

        keyGenerator.run {
            init(keyGenParameterSpec)
            return keyStoreOperation("AES generateKey") { generateKey() }
        }
    }

    private fun createIntegrityKey(): SecretKey {
        val keyGenerator = KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, ANDROID_KEY_STORE)
        val keyGenParameterSpec = KeyGenParameterSpec.Builder(
            INTEGRITY_KEY_ALIAS,
            PURPOSE_SIGN or PURPOSE_VERIFY
        )
            .build()

        keyGenerator.run {
            init(keyGenParameterSpec)
            return keyStoreOperation("HMAC generateKey") { generateKey() }
        }
    }

    private fun calculateHmacValue(
        integrityKey: SecretKey,
        encryptedData: ByteArray,
        initialVector: ByteArray
    ): ByteArray {
        val input = encryptedData + initialVector
        val mac = Mac.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256)
        keyStoreOperation("HMAC init") { mac.init(integrityKey) }
        return keyStoreOperation("HMAC doFinal") { mac.doFinal(input) }
    }

    private inline fun <T> keyStoreOperation(name: String, operation: () -> T): T {
        try {
            return operation()
        } catch (e: Exception) {
            Log.w("StringAesCipher", "$name failed", e)
            throw e
        }
    }

    /**
     * Validate the HMAC value
     *
     * @throws SecurityException if the HMAC value doesn't match with [encryptedData]
     */
    private fun CipherData.verifyHmacValue(integrityKey: SecretKey) {
        val expectedHmacValue: ByteArray = calculateHmacValue(
            integrityKey = integrityKey,
            encryptedData = encryptedData,
            initialVector = initialVector
        )

        if (!MessageDigest.isEqual(expectedHmacValue, hmacValue)) {
            throw SecurityException("Cipher text has been tampered with.")
        }
    }

    companion object {
        private const val AES_KEY_ALIAS =
            "com.linecorp.android.security.encryption.StringAesCipher"

        private const val INTEGRITY_KEY_ALIAS =
            "com.linecorp.android.security.encryption.StringAesCipher.INTEGRITY_KEY"

        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val KEY_SIZE_IN_BIT = 256

        private const val TRANSFORMATION_FORMAT =
            KeyProperties.KEY_ALGORITHM_AES +
                "/${KeyProperties.BLOCK_MODE_CBC}" +
                "/${KeyProperties.ENCRYPTION_PADDING_PKCS7}"
    }
}
