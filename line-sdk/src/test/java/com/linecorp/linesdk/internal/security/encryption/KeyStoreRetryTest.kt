package com.linecorp.linesdk.internal.security.encryption

import android.security.KeyStoreException
import com.linecorp.linesdk.internal.security.encryption.KeyStoreRetry.Operation.KEY_GENERATION
import com.linecorp.linesdk.internal.security.encryption.KeyStoreRetry.Operation.KEY_USE
import java.security.ProviderException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock

class KeyStoreRetryTest {
    private val failure = mock(KeyStoreException::class.java)

    @Test
    fun transientKeyGenerationFailureUsesFirstPlatformBackoff() {
        doReturn(true).`when`(failure).isTransientFailure
        doReturn(KeyStoreException.RETRY_WITH_EXPONENTIAL_BACKOFF).`when`(failure).retryPolicy
        doReturn(KeyStoreException.ERROR_KEYMINT_FAILURE).`when`(failure).numericErrorCode
        assertEquals(5_000L, KeyStoreRetry.platformRetryDelayMillis(KEY_GENERATION, failure, null))

        doReturn(KeyStoreException.ERROR_KEY_OPERATION_EXPIRED).`when`(failure).numericErrorCode
        assertEquals(0L, KeyStoreRetry.platformRetryDelayMillis(KEY_USE, failure, null))
        assertEquals(125L, KeyStoreRetry.platformRetryDelayMillis(KEY_USE, failure, 125L))
        assertNull(KeyStoreRetry.platformRetryDelayMillis(KEY_GENERATION, failure, null))
    }

    @Test
    fun permanentFailuresAndPoliciesThatRequireExternalActionAreNotRetried() {
        doReturn(KeyStoreException.RETRY_WITH_EXPONENTIAL_BACKOFF).`when`(failure).retryPolicy
        assertNull(KeyStoreRetry.platformRetryDelayMillis(KEY_GENERATION, failure, null))
        doReturn(true).`when`(failure).isTransientFailure
        doReturn(KeyStoreException.RETRY_WHEN_CONNECTIVITY_AVAILABLE).`when`(failure).retryPolicy
        assertNull(KeyStoreRetry.platformRetryDelayMillis(KEY_GENERATION, failure, null))
        doReturn(KeyStoreException.RETRY_WITH_EXPONENTIAL_BACKOFF).`when`(failure).retryPolicy
        doReturn(true).`when`(failure).requiresUserAuthentication()
        assertNull(KeyStoreRetry.platformRetryDelayMillis(KEY_GENERATION, failure, null))
    }

    @Test
    fun olderPlatformsRequireAnExactKeystoreCauseAndMatchingOperation() {
        val wrapped = ProviderException("Keystore operation failed", failure)
        doReturn("Invalid operation handle").`when`(failure).message
        assertEquals(0L, KeyStoreRetry.retryDelayMillis(KEY_USE, wrapped))
        assertNull(KeyStoreRetry.retryDelayMillis(KEY_GENERATION, wrapped))
        doReturn("-28").`when`(failure).message
        assertEquals(0L, KeyStoreRetry.retryDelayMillis(KEY_USE, wrapped))
        doReturn("-49").`when`(failure).message
        assertEquals(5_000L, KeyStoreRetry.retryDelayMillis(KEY_GENERATION, wrapped))
        assertNull(KeyStoreRetry.retryDelayMillis(KEY_USE, wrapped))

        for (message in listOf("Memory allocation failed", "Unknown error", "-22", "vendor error -49")) {
            doReturn(message).`when`(failure).message
            assertNull(KeyStoreRetry.retryDelayMillis(KEY_GENERATION, wrapped))
        }
        assertNull(KeyStoreRetry.retryDelayMillis(KEY_USE, ProviderException("Invalid operation handle")))
    }

    @Test
    fun legacyInvalidHmacHandleRetriesTheFailedOperation() {
        for (message in listOf("Invalid operation handle", "-28")) {
            doReturn(message).`when`(failure).message
            val reportedFailure = ProviderException("Keystore operation failed", failure)
            var attempts = 0

            KeyStoreRetry().run(KEY_USE) {
                if (++attempts == 1) throw reportedFailure
            }

            assertEquals(2, attempts)
        }
    }
}
