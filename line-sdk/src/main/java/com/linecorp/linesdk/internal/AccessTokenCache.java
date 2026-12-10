package com.linecorp.linesdk.internal;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.linecorp.linesdk.internal.security.encryption.EncryptionException;
import com.linecorp.linesdk.internal.security.encryption.KeyNotFoundException;
import com.linecorp.linesdk.internal.security.encryption.KeyStoreRetry;
import com.linecorp.linesdk.internal.security.encryption.StringAesCipher;
import com.linecorp.linesdk.internal.security.encryption.StringCipher;
import com.linecorp.linesdk.utils.ObjectUtils;

import java.security.InvalidKeyException;
import java.security.KeyStoreException;
import java.security.ProviderException;
import java.security.UnrecoverableEntryException;
import java.util.Map;
import java.util.WeakHashMap;

import javax.crypto.BadPaddingException;
import javax.crypto.IllegalBlockSizeException;

/**
 * Class to cache {@link InternalAccessToken}.
 */
public class AccessTokenCache {
    private static final String SHARED_PREFERENCE_KEY_PREFIX = "com.linecorp.linesdk.accesstoken.";

    private static final String DATA_KEY_ACCESS_TOKEN = "accessToken";
    private static final String DATA_KEY_EXPIRES_IN_MILLIS = "expiresIn";
    private static final String DATA_KEY_ISSUED_CLIENT_TIME_MILLIS = "issuedClientTime";
    private static final String DATA_KEY_REFRESH_TOKEN = "refreshToken";

    private static final long NO_DATA = -1;

    // Cache instances for the same channel share these preferences. The version advances only
    // when a login saves a token or the cache is explicitly cleared.
    private static final Map<SharedPreferences, Long> LAST_MUTATION = new WeakHashMap<>();
    private static long mutationSequence;

    @NonNull
    private final Context context;
    @NonNull
    private final String sharedPreferenceKey;
    @NonNull
    private final StringCipher encryptor;

    public AccessTokenCache(@NonNull Context context, @NonNull String channelId) {
        this(context.getApplicationContext(), channelId, EncryptorHolder.getEncryptor());
    }

    @VisibleForTesting
    public AccessTokenCache(
            @NonNull Context context,
            @NonNull String  channelId,
            @NonNull StringCipher encryptor) {
        this.context = context;
        sharedPreferenceKey = SHARED_PREFERENCE_KEY_PREFIX + channelId;
        this.encryptor = encryptor;
    }

    public void clear() {
        SharedPreferences preferences = context.getSharedPreferences(sharedPreferenceKey, Context.MODE_PRIVATE);
        clear(preferences, null);
    }

    // Clears unless a login or logout happened after the version was read.
    public void clear(long version) {
        SharedPreferences preferences = context.getSharedPreferences(sharedPreferenceKey, Context.MODE_PRIVATE);
        synchronized (LAST_MUTATION) {
            if (versionOf(preferences) == version) {
                clear(preferences, null);
            }
        }
    }

    private static void clear(SharedPreferences preferences, @Nullable Map<String, ?> expectedRecord) {
        synchronized (LAST_MUTATION) {
            if (expectedRecord != null && !expectedRecord.equals(preferences.getAll())) {
                return;
            }
            // Only an explicit logout supersedes saves in progress; removing an unreadable record does not.
            if (expectedRecord == null) {
                LAST_MUTATION.put(preferences, ++mutationSequence);
            }
            preferences.edit().clear().apply();
        }
    }

    public long getVersion() {
        SharedPreferences preferences = context.getSharedPreferences(sharedPreferenceKey, Context.MODE_PRIVATE);
        synchronized (LAST_MUTATION) {
            return versionOf(preferences);
        }
    }

    public void saveAccessToken(@NonNull InternalAccessToken accessToken) {
        SharedPreferences preferences = context.getSharedPreferences(sharedPreferenceKey, Context.MODE_PRIVATE);
        final long write;
        synchronized (LAST_MUTATION) {
            write = ++mutationSequence;
        }
        SharedPreferences.Editor editor = encryptedEditor(preferences, accessToken);
        synchronized (LAST_MUTATION) {
            if (versionOf(preferences) > write) {
                throw new EncryptionException("Token cache changed while saving");
            }
            LAST_MUTATION.put(preferences, write);
            editor.apply();
        }
    }

    // Returns false without writing if a login or logout happened after the version was read.
    public boolean updateAccessToken(@NonNull InternalAccessToken accessToken, long version) {
        SharedPreferences preferences = context.getSharedPreferences(sharedPreferenceKey, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = encryptedEditor(preferences, accessToken);
        synchronized (LAST_MUTATION) {
            if (versionOf(preferences) != version) {
                return false;
            }
            editor.apply();
            return true;
        }
    }

    private static long versionOf(@NonNull SharedPreferences preferences) {
        Long version = LAST_MUTATION.get(preferences);
        return version == null ? 0 : version;
    }

    @NonNull
    private SharedPreferences.Editor encryptedEditor(
            @NonNull SharedPreferences preferences, @NonNull InternalAccessToken accessToken) {
        StringCipher cipher = cipherForTokenOperation();
        return preferences.edit()
                .putString(DATA_KEY_ACCESS_TOKEN,
                        cipher.encrypt(context, accessToken.getAccessToken()))
                .putString(DATA_KEY_EXPIRES_IN_MILLIS,
                        cipher.encrypt(context, String.valueOf(accessToken.getExpiresInMillis())))
                .putString(DATA_KEY_ISSUED_CLIENT_TIME_MILLIS,
                        cipher.encrypt(context, String.valueOf(accessToken.getIssuedClientTimeMillis())))
                .putString(DATA_KEY_REFRESH_TOKEN,
                        cipher.encrypt(context, accessToken.getRefreshToken()));
    }

    @Nullable
    public InternalAccessToken getAccessToken() {
        SharedPreferences sharedPreferences =
                context.getSharedPreferences(sharedPreferenceKey, Context.MODE_PRIVATE);
        Map<String, ?> record = sharedPreferences.getAll();
        StringCipher cipher = cipherForTokenOperation();
        try {
            String accessToken = decryptToString(cipher, (String) record.get(DATA_KEY_ACCESS_TOKEN));
            long expiresIn = decryptToLong(cipher, (String) record.get(DATA_KEY_EXPIRES_IN_MILLIS));
            long issuedClientTime = decryptToLong(cipher, (String) record.get(DATA_KEY_ISSUED_CLIENT_TIME_MILLIS));
            if (TextUtils.isEmpty(accessToken) || expiresIn == NO_DATA || issuedClientTime == NO_DATA) {
                return null;
            }

            String refreshToken = decryptToString(cipher, (String) record.get(DATA_KEY_REFRESH_TOKEN));
            return new InternalAccessToken(accessToken, expiresIn, issuedClientTime,
                    ObjectUtils.defaultIfNull(refreshToken, ""));
        } catch (EncryptionException exception) {
            if (!shouldKeepCiphertext(exception)) {
                clear(sharedPreferences, record);
            }
            throw exception;
        }
    }

    private static boolean shouldKeepCiphertext(@NonNull EncryptionException exception) {
        boolean providerFailure = false;
        for (Throwable cause = exception.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof KeyPermanentlyInvalidatedException || cause instanceof BadPaddingException
                    || cause instanceof KeyNotFoundException) {
                return false;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && cause instanceof android.security.KeyStoreException) {
                int code = ((android.security.KeyStoreException) cause).getNumericErrorCode();
                if (code == android.security.KeyStoreException.ERROR_KEY_DOES_NOT_EXIST
                        || code == android.security.KeyStoreException.ERROR_KEY_CORRUPTED) {
                    return false;
                }
                providerFailure = true;
            }
            // Older Keystores can wrap service failures from Cipher.doFinal in
            // IllegalBlockSizeException without a public Android Keystore error code.
            if (cause instanceof ProviderException || cause instanceof InvalidKeyException
                    || cause instanceof KeyStoreException || cause instanceof UnrecoverableEntryException
                    || KeyStoreRetry.isLegacyKeyStoreException(cause)
                    || (cause instanceof IllegalBlockSizeException && cause.getCause() != null)) {
                providerFailure = true;
            }
        }
        return providerFailure;
    }

    @NonNull
    private StringCipher cipherForTokenOperation() {
        return encryptor instanceof StringAesCipher
                ? ((StringAesCipher) encryptor).forTokenOperation() : encryptor;
    }

    @Nullable
    private String decryptToString(@NonNull StringCipher cipher, @Nullable String target) {
        if (target == null) {
            return null;
        }
        return cipher.decrypt(context, target);
    }

    private long decryptToLong(@NonNull StringCipher cipher, @Nullable String target) {
        if (target == null) {
            return NO_DATA;
        }
        String decryptedValue = cipher.decrypt(context, target);
        try {
            return Long.valueOf(decryptedValue);
        } catch (NumberFormatException e) {
            return NO_DATA;
        }
    }
}
