package com.linecorp.linesdk.internal.security.encryption

import android.content.Context
import android.os.SystemClock
import android.security.keystore.BackendBusyException
import android.util.Base64
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.linecorp.linesdk.internal.AccessTokenCache
import com.linecorp.linesdk.internal.InternalAccessToken
import java.security.KeyStore
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StringAesCipherTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val channelId = "StringAesCipherTest"
    private val prefs = context.getSharedPreferences(
        "com.linecorp.linesdk.accesstoken.$channelId", Context.MODE_PRIVATE
    )
    private val token = InternalAccessToken("access", 120, 37, "refresh")

    @Test
    fun coldCacheReadsTokenWrittenInV513Format() {
        StringAesCipher().initialize(context)
        val aesKey = keyStore.getKey(AES_ALIAS, null)
        val mac = Mac.getInstance("HmacSHA256").apply { init(keyStore.getKey(HMAC_ALIAS, null)) }
        val editor = prefs.edit()
        // v5.13.0 reused this Mac across fields and signed ciphertext followed by IV.
        val fields = mapOf(
            "accessToken" to "access", "expiresIn" to "120",
            "issuedClientTime" to "37", "refreshToken" to "refresh"
        )
        for ((field, value) in fields) {
            val cipher = Cipher.getInstance("AES/CBC/PKCS7Padding")
            cipher.init(Cipher.ENCRYPT_MODE, aesKey)
            val ciphertext = cipher.doFinal(value.toByteArray())
            val tag = mac.doFinal(ciphertext + cipher.iv)
            val encoded = listOf(ciphertext, cipher.iv, tag)
                .joinToString(";") { Base64.encodeToString(it, Base64.NO_WRAP) }
            editor.putString(field, encoded)
        }
        editor.apply()

        assertEquals(token, AccessTokenCache(context, channelId, StringAesCipher()).accessToken)
    }

    @Test
    fun coldRoundTripRejectsTamperedRefreshTokenAndClearsRecord() {
        AccessTokenCache(context, channelId, StringAesCipher()).saveAccessToken(token)
        val reader = AccessTokenCache(context, channelId, StringAesCipher())
        assertEquals(token, reader.accessToken)

        val parts = prefs.getString("refreshToken", null)!!.split(";").toMutableList()
        val tag = Base64.decode(parts[2], Base64.NO_WRAP)
        tag[0] = (tag[0].toInt() xor 1).toByte()
        parts[2] = Base64.encodeToString(tag, Base64.NO_WRAP)
        prefs.edit().putString("refreshToken", parts.joinToString(";")).apply()

        val failure = assertThrows(EncryptionException::class.java) { reader.accessToken }
        assertTrue(failure.cause is SecurityException)
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun firstWriteAfterPrewarmUsesTheCurrentIntegrityKey() {
        val cipher = StringAesCipher()
        cipher.initialize(context)
        keyStore.deleteEntry(HMAC_ALIAS)

        val encrypted = cipher.encrypt(context, "access")
        assertEquals("access", StringAesCipher().decrypt(context, encrypted))
    }

    @Test
    fun readingWithAnUnavailableKeyPreservesTheRecordWithoutReplacingTheKey() {
        val cache = AccessTokenCache(context, channelId, StringAesCipher())
        for (alias in listOf(HMAC_ALIAS, AES_ALIAS)) {
            cache.saveAccessToken(token)
            val record = prefs.all
            keyStore.deleteEntry(alias)

            assertThrows(EncryptionException::class.java) { cache.accessToken }
            assertFalse(keyStore.containsAlias(alias))
            assertEquals(record, prefs.all)
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun mainThreadPropagatesFailureWhenKeystoreRequiresBackoff() {
        var calls = 0
        val failure: ProviderException = BackendBusyException(100)
        var result: Throwable? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            result = runCatching {
                KeyStoreRetry().run(KeyStoreRetry.Operation.HMAC) {
                    calls++
                    throw failure
                }
            }.exceptionOrNull()
        }
        assertSame(failure, result)
        assertEquals(1, calls)
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun workerHonorsKeystoreBackoffHint() {
        val retry = KeyStoreRetry()
        val backoffMillis = 75L
        var attempts = 0
        val start = SystemClock.elapsedRealtime()
        retry.run(KeyStoreRetry.Operation.KEY_GENERATION) {
            if (++attempts == 1) throw BackendBusyException(backoffMillis)
        }
        assertEquals(2, attempts)
        assertTrue(SystemClock.elapsedRealtime() - start >= backoffMillis)
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun cancellingBackoffPreservesFailureAndInterruptStatus() {
        val failure: ProviderException = BackendBusyException(5_000)
        val entered = CountDownLatch(1)
        var interruptedAttempts = 0
        var result: Throwable? = null
        var wasInterrupted = false
        val worker = Thread {
            result = runCatching {
                KeyStoreRetry().run(KeyStoreRetry.Operation.KEY_GENERATION) {
                    interruptedAttempts++
                    entered.countDown()
                    throw failure
                }
            }.exceptionOrNull()
            wasInterrupted = Thread.currentThread().isInterrupted
        }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
        } finally {
            worker.interrupt()
            worker.join(2_000)
        }
        assertFalse(worker.isAlive)
        assertSame(failure, result)
        assertTrue(wasInterrupted)
        assertEquals(1, interruptedAttempts)
    }

    private companion object {
        const val AES_ALIAS = "com.linecorp.android.security.encryption.StringAesCipher"
        const val HMAC_ALIAS = "$AES_ALIAS.INTEGRITY_KEY"
    }
}
