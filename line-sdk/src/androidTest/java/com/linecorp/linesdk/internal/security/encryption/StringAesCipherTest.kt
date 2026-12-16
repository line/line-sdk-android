package com.linecorp.linesdk.internal.security.encryption

import android.content.Context
import android.os.SystemClock
import android.security.KeyStoreException
import android.security.keystore.BackendBusyException
import android.util.Base64
import androidx.annotation.RequiresApi
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.linecorp.linesdk.internal.AccessTokenCache
import com.linecorp.linesdk.internal.InternalAccessToken
import java.security.KeyStore
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock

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

        tamperWithRefreshTokenHmac()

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
    @SdkSuppress(minSdkVersion = 31)
    fun readingWithADeletedKeyClearsTheRecordWithoutReplacingTheKey() {
        val cache = AccessTokenCache(context, channelId, StringAesCipher())
        for (alias in listOf(HMAC_ALIAS, AES_ALIAS)) {
            cache.saveAccessToken(token)
            keyStore.deleteEntry(alias)

            val failure = assertThrows(EncryptionException::class.java) { cache.accessToken }
            assertTrue(failure.cause is KeyNotFoundException)
            assertFalse(keyStore.containsAlias(alias))
            assertTrue(prefs.all.isEmpty())
        }
    }

    @Test
    @SdkSuppress(maxSdkVersion = 30)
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
    fun keyGenerationRetryRechecksAliasAndOnlyCreatesAnotherGeneratorWhenNeeded() {
        for (persistedBeforeFailure in listOf(false, true)) {
            keyStore.deleteEntry(AES_ALIAS)
            val generators = mutableListOf<KeyGenerator>()
            val cipher = StringAesCipher({ generator ->
                if (generator.algorithm == "AES") {
                    generators.add(generator)
                    if (generators.size == 1) {
                        if (persistedBeforeFailure) generator.generateKey()
                        throw BackendBusyException(0)
                    }
                }
                generator.generateKey()
            }, finishHmac = Mac::doFinal)

            val encrypted = cipher.encrypt(context, "access")
            assertEquals("access", StringAesCipher().decrypt(context, encrypted))
            assertEquals(if (persistedBeforeFailure) 1 else 2, generators.size)
            if (!persistedBeforeFailure) assertNotSame(generators[0], generators[1])
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun retryingAesGenerationConsumesTheSameAllowanceAsHmac() {
        keyStore.deleteEntry(AES_ALIAS)
        var aesAttempts = 0
        var hmacAttempts = 0
        val cipher = StringAesCipher({ generator ->
            if (generator.algorithm == "AES") {
                aesAttempts++
                if (aesAttempts == 1) throw BackendBusyException(0)
            }
            generator.generateKey()
        }) { mac, input ->
            mac.doFinal(input)
            hmacAttempts++
            throw BackendBusyException(0)
        }
        val cache = AccessTokenCache(context, channelId, cipher)
        val record = prefs.all
        assertThrows(EncryptionException::class.java) { cache.saveAccessToken(token) }
        assertEquals(2, aesAttempts)
        assertEquals(1, hmacAttempts)
        assertEquals(record, prefs.all)
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun hmacRetryUsesFreshMacAndIdenticalBytesForBothWriteAndRead() {
        assertHmacRecovery(ProviderException(BackendBusyException(0)))
    }

    @Test
    @SdkSuppress(minSdkVersion = 33)
    fun expiredHmacHandleRetriesOnTheMainThreadAndSavesTheToken() {
        assertHmacRecovery(expiredOperationFailure())
    }

    private fun assertHmacRecovery(failure: ProviderException) {
        val macs = mutableListOf<Mac>()
        val inputs = mutableListOf<ByteArray>()
        var failAt = 1
        val cipher = StringAesCipher(KeyGenerator::generateKey) { mac, input ->
            macs.add(mac)
            inputs.add(input.copyOf())
            val value = mac.doFinal(input)
            if (macs.size == failAt) throw failure
            value
        }
        val cache = AccessTokenCache(context, channelId, cipher)
        cache.clear()
        val save = FutureTask { cache.saveAccessToken(token) }
        InstrumentationRegistry.getInstrumentation().runOnMainSync(save)
        save.get()
        assertEquals(5, macs.size)
        assertNotSame(macs[0], macs[1])
        assertArrayEquals(inputs[0], inputs[1])
        assertEquals(token, AccessTokenCache(context, channelId, StringAesCipher()).accessToken)

        macs.clear()
        inputs.clear()
        assertEquals(token, cache.accessToken)
        assertEquals(5, macs.size)
        assertNotSame(macs[0], macs[1])
        assertArrayEquals(inputs[0], inputs[1])

        tamperWithRefreshTokenHmac()
        failAt = 4
        macs.clear()
        inputs.clear()
        val tampered = assertThrows(EncryptionException::class.java) { cache.accessToken }
        assertTrue(tampered.cause is SecurityException)
        assertEquals(5, macs.size)
        assertNotSame(macs[3], macs[4])
        assertArrayEquals(inputs[3], inputs[4])
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    @SdkSuppress(minSdkVersion = 33)
    fun repeatedHmacHandleExpiryPreservesThePreviousToken() {
        val original = AccessTokenCache(context, channelId, StringAesCipher())
        original.saveAccessToken(token)
        val record = prefs.all
        val failure = expiredOperationFailure()
        var attempts = 0
        val cipher = StringAesCipher(KeyGenerator::generateKey) { mac, input ->
            val tag = mac.doFinal(input)
            if (++attempts <= 2) throw failure
            tag
        }
        val writer = AccessTokenCache(context, channelId, cipher)
        val replacement = InternalAccessToken("new", 150, 50, "new-refresh")

        val error = assertThrows(EncryptionException::class.java) { writer.saveAccessToken(replacement) }
        assertSame(failure, error.cause)
        assertEquals(2, attempts)
        assertEquals(record, prefs.all)
        assertEquals(token, original.accessToken)
    }

    @Test
    @SdkSuppress(minSdkVersion = 33)
    fun expiredAesHandleRetriesOnceWithAFreshCipher() {
        val failure = expiredOperationFailure()
        val ciphers = mutableListOf<Cipher>()
        var failHmac = false
        val cipher = StringAesCipher(KeyGenerator::generateKey, { aes, input ->
            ciphers.add(aes)
            val output = aes.doFinal(input)
            if (ciphers.size == 1) throw failure
            output
        }) { mac, input ->
            val tag = mac.doFinal(input)
            if (failHmac) throw failure
            tag
        }
        val cache = AccessTokenCache(context, channelId, cipher)

        cache.saveAccessToken(token)
        assertEquals(5, ciphers.size)
        assertNotSame(ciphers[0], ciphers[1])
        ciphers.clear()
        assertEquals(token, cache.accessToken)
        assertEquals(5, ciphers.size)
        assertNotSame(ciphers[0], ciphers[1])

        // The AES retry used the token operation's only extra attempt, so the HMAC failure is final.
        val record = prefs.all
        ciphers.clear()
        failHmac = true
        val replacement = InternalAccessToken("new", 150, 50, "new-refresh")
        assertSame(failure, assertThrows(EncryptionException::class.java) { cache.saveAccessToken(replacement) }.cause)
        assertEquals(record, prefs.all)
    }

    @RequiresApi(33)
    private fun expiredOperationFailure(): ProviderException {
        // API 33+ exposes KeyMint's invalid operation handle (-28) as this public error code.
        val cause = mock(KeyStoreException::class.java)
        doReturn(KeyStoreException.ERROR_KEY_OPERATION_EXPIRED).`when`(cause).numericErrorCode
        doReturn(true).`when`(cause).isTransientFailure
        doReturn(KeyStoreException.RETRY_WITH_EXPONENTIAL_BACKOFF).`when`(cause).retryPolicy
        return ProviderException("Keystore operation failed", cause)
    }

    private fun tamperWithRefreshTokenHmac() {
        val parts = prefs.getString("refreshToken", null)!!.split(";").toMutableList()
        val tag = Base64.decode(parts[2], Base64.NO_WRAP)
        tag[0] = (tag[0].toInt() xor 1).toByte()
        parts[2] = Base64.encodeToString(tag, Base64.NO_WRAP)
        prefs.edit().putString("refreshToken", parts.joinToString(";")).apply()
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun secondFailureInAnotherFieldDoesNotRetryOrReplaceThePreviousRecord() {
        val original = AccessTokenCache(context, channelId, StringAesCipher())
        original.saveAccessToken(token)
        val record = prefs.all
        var calls = 0
        val failure: ProviderException = BackendBusyException(0)
        val flaky = StringAesCipher(KeyGenerator::generateKey) { mac, input ->
            val value = mac.doFinal(input)
            calls++
            if (calls == 1 || calls == 3) throw failure
            value
        }
        val cache = AccessTokenCache(context, channelId, flaky)
        val replacement = InternalAccessToken("new", 150, 50, "new-refresh")
        assertSame(failure, assertThrows(EncryptionException::class.java) { cache.saveAccessToken(replacement) }.cause)
        assertEquals(3, calls)
        assertEquals(record, prefs.all)
        calls = 0
        assertSame(failure, assertThrows(EncryptionException::class.java) { cache.accessToken }.cause)
        assertEquals(3, calls)
        assertEquals(record, prefs.all)
        assertEquals(token, cache.accessToken)
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun mainThreadPropagatesFailureWhenKeystoreRequiresBackoff() {
        var calls = 0
        val failure: ProviderException = BackendBusyException(100)
        var result: Throwable? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            result = runCatching {
                KeyStoreRetry().run(KeyStoreRetry.Operation.KEY_USE) {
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

    @Test
    fun ambiguousProviderFailureIsPropagatedWithoutRetry() {
        val failure = ProviderException("Memory allocation failed")
        var calls = 0
        val cipher = StringAesCipher(KeyGenerator::generateKey) { mac, input ->
            mac.doFinal(input)
            calls++
            throw failure
        }
        assertSame(failure, assertThrows(EncryptionException::class.java) { cipher.encrypt(context, "access") }.cause)
        assertEquals(1, calls)
    }

    private companion object {
        const val AES_ALIAS = "com.linecorp.android.security.encryption.StringAesCipher"
        const val HMAC_ALIAS = "$AES_ALIAS.INTEGRITY_KEY"
    }
}
