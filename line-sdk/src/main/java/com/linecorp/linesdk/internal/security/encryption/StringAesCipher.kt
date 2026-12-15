package com.linecorp.linesdk.internal.security.encryption

import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProperties.PURPOSE_DECRYPT
import android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
import android.security.keystore.KeyProperties.PURPOSE_SIGN
import android.security.keystore.KeyProperties.PURPOSE_VERIFY
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.linecorp.linesdk.internal.security.encryption.KeyStoreRetry.Operation.KEY_GENERATION
import com.linecorp.linesdk.internal.security.encryption.KeyStoreRetry.Operation.KEY_USE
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
class StringAesCipher @VisibleForTesting internal constructor(
    private val generateKey: (KeyGenerator) -> SecretKey,
    private val finishCipher: (Cipher, ByteArray) -> ByteArray = Cipher::doFinal,
    private val finishHmac: (Mac, ByteArray) -> ByteArray
) : StringCipher {
    constructor() : this(KeyGenerator::generateKey, Cipher::doFinal, Mac::doFinal)

    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(ANDROID_KEY_STORE).also {
            it.load(null)
        }
    }

    override fun initialize(context: Context) {
        getOrCreateAesKey()
        getOrCreateIntegrityKey()
    }

    @JvmName("forTokenOperation")
    internal fun forTokenOperation(): StringCipher {
        val operation = TokenOperation()
        return object : StringCipher by this {
            override fun encrypt(context: Context, plainText: String) =
                this@StringAesCipher.encrypt(plainText, operation)

            override fun decrypt(context: Context, cipherText: String) =
                this@StringAesCipher.decrypt(cipherText, operation)
        }
    }

    override fun encrypt(context: Context, plainText: String) = encrypt(plainText, TokenOperation())

    private fun encrypt(plainText: String, operation: TokenOperation): String {
        try {
            val secretKey = operation.aesKeyForWrite()
            val (encryptedData, iv) = operation.retry.run(KEY_USE) {
                synchronized(this) {
                    val cipher = Cipher.getInstance(TRANSFORMATION_FORMAT)
                    keyStoreOperation("AES init") { cipher.init(Cipher.ENCRYPT_MODE, secretKey) }
                    val encrypted = keyStoreOperation("AES doFinal") {
                        finishCipher(cipher, plainText.toByteArray())
                    }
                    encrypted to cipher.iv
                }
            }
            val integrityKey = operation.integrityKeyForWrite()
            val hmac = calculateHmacValue(integrityKey, encryptedData, iv, operation.retry)
            return CipherData(encryptedData, iv, hmac).encodeToBase64String()
        } catch (e: Exception) {
            throw EncryptionException("Failed to encrypt", e)
        }
    }

    override fun decrypt(context: Context, cipherText: String) = decrypt(cipherText, TokenOperation())

    private fun decrypt(cipherText: String, operation: TokenOperation): String {
        try {
            val data = CipherData.decodeFromBase64String(cipherText)
            data.verifyHmacValue(operation.storedIntegrityKey(), operation.retry)
            val secretKey = operation.storedAesKey()
            val iv = IvParameterSpec(data.initialVector)
            val decryptedData = operation.retry.run(KEY_USE) {
                synchronized(this) {
                    val cipher = Cipher.getInstance(TRANSFORMATION_FORMAT)
                    keyStoreOperation("AES init") { cipher.init(Cipher.DECRYPT_MODE, secretKey, iv) }
                    keyStoreOperation("AES doFinal") { finishCipher(cipher, data.encryptedData) }
                }
            }
            return String(decryptedData)
        } catch (e: Exception) {
            throw EncryptionException("Failed to decrypt", e)
        }
    }

    // Shared by all four fields: before API 31 each key lookup can return null on a service failure.
    private inner class TokenOperation {
        val retry = KeyStoreRetry()
        private var aesKey: SecretKey? = null
        private var integrityKey: SecretKey? = null

        // Each attempt rechecks the alias; a failed generateKey may still have persisted a key.
        fun aesKeyForWrite(): SecretKey =
            aesKey ?: retry.run(KEY_GENERATION) { getOrCreateAesKey() }.also { aesKey = it }

        fun integrityKeyForWrite(): SecretKey =
            integrityKey ?: retry.run(KEY_GENERATION) { getOrCreateIntegrityKey() }
                .also { integrityKey = it }

        fun storedAesKey(): SecretKey =
            aesKey ?: requireStoredKey(AES_KEY_ALIAS).also { aesKey = it }

        fun storedIntegrityKey(): SecretKey =
            integrityKey ?: requireStoredKey(INTEGRITY_KEY_ALIAS).also { integrityKey = it }
    }

    private fun getOrCreateAesKey(): SecretKey = getOrCreateKey(AES_KEY_ALIAS, ::createAesKey)

    private fun getOrCreateIntegrityKey(): SecretKey =
        getOrCreateKey(INTEGRITY_KEY_ALIAS, ::createIntegrityKey)

    private fun getOrCreateKey(alias: String, createKey: () -> SecretKey): SecretKey {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            synchronized(this) { storedKey(alias) }?.let { return it }
            // getKey() also returns null on a Keystore failure here; wait before replacing a shared key.
            if (Looper.myLooper() != Looper.getMainLooper()) {
                SystemClock.sleep(LEGACY_MISSING_KEY_RECHECK_MILLIS)
            }
        }
        return synchronized(this) { storedKey(alias) ?: createKey() }
    }

    // A replacement key cannot authenticate or decrypt an existing record.
    @Synchronized
    private fun requireStoredKey(alias: String): SecretKey {
        storedKey(alias)?.let { return it }
        // Before keystore2 (API 31), getKey() also returns null when the Keystore service fails.
        throw if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            KeyNotFoundException(alias)
        } else {
            UnrecoverableKeyException("Keystore key unavailable: $alias")
        }
    }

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
            return keyStoreOperation("AES generateKey") { generateKey(this) }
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
            return keyStoreOperation("HMAC generateKey") { generateKey(this) }
        }
    }

    private fun calculateHmacValue(
        integrityKey: SecretKey,
        encryptedData: ByteArray,
        initialVector: ByteArray,
        retry: KeyStoreRetry
    ): ByteArray {
        val input = encryptedData + initialVector
        return retry.run(KEY_USE) {
            synchronized(this) {
                val mac = Mac.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256)
                keyStoreOperation("HMAC init") { mac.init(integrityKey) }
                keyStoreOperation("HMAC doFinal") { finishHmac(mac, input) }
            }
        }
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
    private fun CipherData.verifyHmacValue(integrityKey: SecretKey, retry: KeyStoreRetry) {
        val expectedHmacValue: ByteArray = calculateHmacValue(
            integrityKey = integrityKey,
            encryptedData = encryptedData,
            initialVector = initialVector,
            retry = retry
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
        private const val LEGACY_MISSING_KEY_RECHECK_MILLIS = 500L

        private const val TRANSFORMATION_FORMAT =
            KeyProperties.KEY_ALGORITHM_AES +
                "/${KeyProperties.BLOCK_MODE_CBC}" +
                "/${KeyProperties.ENCRYPTION_PADDING_PKCS7}"
    }
}
