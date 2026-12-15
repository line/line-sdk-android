package com.linecorp.linesdk.internal;

import android.content.Context;
import android.security.keystore.KeyPermanentlyInvalidatedException;

import com.linecorp.linesdk.internal.security.encryption.EncryptionException;
import com.linecorp.linesdk.internal.security.encryption.StringCipher;
import com.linecorp.linesdk.TestConfig;
import com.linecorp.linesdk.TestStringCipher;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.security.ProviderException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * Test for {@link AccessTokenCache}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = TestConfig.TARGET_SDK_VERSION)
public class AccessTokenCacheTest {
    private static final String CHANNEL_ID1 = "1";
    private static final String CHANNEL_ID2 = "2";

    private StringCipher encryptor;

    @Before
    public void setUp() {
        encryptor = new TestStringCipher();
    }

    @Test
    public void test() {
        Context context = RuntimeEnvironment.application;
        AccessTokenCache cache1 = new AccessTokenCache(context, CHANNEL_ID1, encryptor);
        AccessTokenCache cache2 = new AccessTokenCache(context, CHANNEL_ID2, encryptor);

        assertNull(cache1.getAccessToken());
        assertNull(cache2.getAccessToken());

        cache1.saveAccessToken(
                new InternalAccessToken("accessToken1", Long.MIN_VALUE, Long.MAX_VALUE, "refreshToken1"));
        cache2.saveAccessToken(
                new InternalAccessToken("accessToken2", 2, 10, "refreshToken2"));

        assertEquals(
                new InternalAccessToken("accessToken1", Long.MIN_VALUE, Long.MAX_VALUE, "refreshToken1"),
                cache1.getAccessToken());
        assertEquals(
                new InternalAccessToken("accessToken2", 2, 10, "refreshToken2"),
                cache2.getAccessToken());

        cache1.clear();

        assertNull(cache1.getAccessToken());
        assertEquals(
                new InternalAccessToken("accessToken2", 2, 10, "refreshToken2"),
                cache2.getAccessToken());
    }

    @Test
    public void providerFailureOnAnyFieldPreservesTheTokenForTheNextRead() {
        Context context = RuntimeEnvironment.application;
        InternalAccessToken token = new InternalAccessToken("access", 120, 37, "refresh");
        StringCipher failingCipher = spy(new TestStringCipher());
        AccessTokenCache cache = new AccessTokenCache(context, CHANNEL_ID1, failingCipher);
        cache.saveAccessToken(token);
        EncryptionException failure = new EncryptionException(new ProviderException("Keystore unavailable"));

        for (String field : new String[]{"access", "120", "37", "refresh"}) {
            doThrow(failure).doCallRealMethod().when(failingCipher)
                    .decrypt(context, encryptor.encrypt(context, field));
            assertSame(failure, assertThrows(EncryptionException.class, cache::getAccessToken));
            assertEquals(token, cache.getAccessToken());
        }
    }

    @Test
    public void permanentlyInvalidatedKeyClearsTheTokenEvenInsideAProviderException() {
        Context context = RuntimeEnvironment.application;
        StringCipher failingCipher = spy(new TestStringCipher());
        AccessTokenCache cache = new AccessTokenCache(context, CHANNEL_ID1, failingCipher);
        cache.saveAccessToken(new InternalAccessToken("access", 120, 37, "refresh"));
        EncryptionException failure = new EncryptionException(
                new ProviderException(new KeyPermanentlyInvalidatedException()));
        doThrow(failure).when(failingCipher).decrypt(context, encryptor.encrypt(context, "refresh"));

        assertSame(failure, assertThrows(EncryptionException.class, cache::getAccessToken));
        assertNull(cache.getAccessToken());
    }

    @Test
    public void olderPlatformKeystoreFailureWithoutAProviderWrapperKeepsTheToken() {
        Context context = RuntimeEnvironment.application;
        StringCipher cipher = spy(new TestStringCipher());
        AccessTokenCache cache = new AccessTokenCache(context, CHANNEL_ID1, cipher);
        InternalAccessToken token = new InternalAccessToken("access", 60, 10, "refresh");
        cache.saveAccessToken(token);
        EncryptionException failure = new EncryptionException(mock(android.security.KeyStoreException.class));
        doThrow(failure).doCallRealMethod().when(cipher).decrypt(context, encryptor.encrypt(context, "access"));

        assertSame(failure, assertThrows(EncryptionException.class, cache::getAccessToken));
        assertEquals(token, cache.getAccessToken());
    }

    @Test
    public void delayedSaveCannotOverwriteANewerSaveOrLogoutFromAnotherCache() {
        Context context = RuntimeEnvironment.application;
        StringCipher delayed = spy(new TestStringCipher());
        AccessTokenCache writer = new AccessTokenCache(context, CHANNEL_ID1, delayed);
        AccessTokenCache other = new AccessTokenCache(context, CHANNEL_ID1, encryptor);
        InternalAccessToken older = new InternalAccessToken("older", 60, 10, "old-refresh");
        InternalAccessToken newer = new InternalAccessToken("newer", 120, 20, "new-refresh");
        doAnswer(call -> {
            other.saveAccessToken(newer);
            return call.callRealMethod();
        }).doAnswer(call -> {
            other.clear();
            return call.callRealMethod();
        }).when(delayed).encrypt(context, "older");

        assertThrows(EncryptionException.class, () -> writer.saveAccessToken(older));
        assertEquals(newer, other.getAccessToken());
        assertThrows(EncryptionException.class, () -> writer.saveAccessToken(older));
        assertNull(other.getAccessToken());
    }

    @Test
    public void failedReadCannotClearAReplacementRecord() {
        Context context = RuntimeEnvironment.application;
        StringCipher delayed = spy(new TestStringCipher());
        AccessTokenCache reader = new AccessTokenCache(context, CHANNEL_ID1, delayed);
        AccessTokenCache writer = new AccessTokenCache(context, CHANNEL_ID1, encryptor);
        InternalAccessToken replacement = new InternalAccessToken("new", 120, 20, "new-refresh");
        writer.saveAccessToken(new InternalAccessToken("old", 60, 10, "old-refresh"));
        doAnswer(call -> {
            writer.saveAccessToken(replacement);
            throw new EncryptionException("Invalid HMAC");
        }).when(delayed).decrypt(context, encryptor.encrypt(context, "old-refresh"));

        assertThrows(EncryptionException.class, reader::getAccessToken);
        assertEquals(replacement, writer.getAccessToken());
    }

    @Test
    public void clearingAnUnreadableRecordDoesNotFailASaveInProgress() {
        Context context = RuntimeEnvironment.application;
        new AccessTokenCache(context, CHANNEL_ID1, encryptor)
                .saveAccessToken(new InternalAccessToken("old", 60, 10, "old-refresh"));
        StringCipher unreadable = spy(new TestStringCipher());
        doThrow(new EncryptionException("Invalid HMAC"))
                .when(unreadable).decrypt(context, encryptor.encrypt(context, "old"));
        AccessTokenCache reader = new AccessTokenCache(context, CHANNEL_ID1, unreadable);
        StringCipher delayed = spy(new TestStringCipher());
        doAnswer(call -> {
            assertThrows(EncryptionException.class, reader::getAccessToken);
            return call.callRealMethod();
        }).when(delayed).encrypt(context, "new");
        InternalAccessToken login = new InternalAccessToken("new", 120, 20, "new-refresh");

        new AccessTokenCache(context, CHANNEL_ID1, delayed).saveAccessToken(login);

        assertEquals(login, new AccessTokenCache(context, CHANNEL_ID1, encryptor).getAccessToken());
    }
}
