package com.linecorp.linesdk.internal.security.encryption

import android.os.Build
import android.os.Looper
import android.security.KeyStoreException
import android.security.keystore.BackendBusyException
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.annotation.RequiresApi

/** One extra Keystore attempt shared by all four fields of a token read or write. */
internal class KeyStoreRetry {
    enum class Operation { KEY_GENERATION, KEY_USE }

    private var used = false

    fun <T> run(operation: Operation, attempt: () -> T): T {
        try {
            return attempt()
        } catch (failure: Exception) {
            if (used || Thread.currentThread().isInterrupted) throw failure
            val delay = retryDelayMillis(operation, failure) ?: throw failure
            if (delay > 0 && Looper.myLooper() == Looper.getMainLooper()) throw failure

            used = true
            if (delay > 0) {
                try {
                    Thread.sleep(delay)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw failure
                }
            }
        }
        return attempt()
    }

    companion object {
        // Android recommends 5–30 seconds for the first exponential backoff.
        private const val FIRST_BACKOFF_MILLIS = 5_000L

        internal fun retryDelayMillis(operation: Operation, failure: Exception): Long? {
            var busyDelay: Long? = null
            for (cause in generateSequence<Throwable>(failure) { it.cause }) {
                if (cause is KeyPermanentlyInvalidatedException) return null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cause is BackendBusyException) {
                    busyDelay = cause.backOffHintMillis
                    if (busyDelay !in 0..FIRST_BACKOFF_MILLIS) return null
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && cause is KeyStoreException) {
                    return platformRetryDelayMillis(operation, cause, busyDelay)
                }
                // Before API 33, AOSP exposes these Keymaster failures as exact diagnostic
                // strings on the platform exception. Other provider messages are ambiguous.
                if (isLegacyKeyStoreException(cause)) {
                    return when {
                        operation == Operation.KEY_USE &&
                            (cause.message == "Invalid operation handle" || cause.message == "-28") -> busyDelay ?: 0L
                        operation == Operation.KEY_GENERATION && cause.message == "-49" ->
                            FIRST_BACKOFF_MILLIS
                        else -> busyDelay
                    }
                }
            }
            return busyDelay
        }

        @JvmStatic
        fun isLegacyKeyStoreException(cause: Throwable): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
                cause.javaClass.name == "android.security.KeyStoreException"

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        internal fun platformRetryDelayMillis(
            operation: Operation,
            cause: KeyStoreException,
            busyDelay: Long?
        ): Long? {
            if (!cause.isTransientFailure || cause.requiresUserAuthentication() ||
                cause.retryPolicy != KeyStoreException.RETRY_WITH_EXPONENTIAL_BACKOFF) {
                return null
            }
            // Android explicitly recommends recreating the crypto object for an expired operation.
            if (cause.numericErrorCode == KeyStoreException.ERROR_KEY_OPERATION_EXPIRED) {
                return if (operation == Operation.KEY_USE) busyDelay ?: 0L else null
            }
            return FIRST_BACKOFF_MILLIS
        }
    }
}
