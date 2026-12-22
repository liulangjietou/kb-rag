package io.kbrag.app.security;

import io.kbrag.common.exception.BizException;
import io.kbrag.domain.config.KbProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CredentialCipherTest {

    private static final String SECRET = "密钥 with spaces: Basic dTpw";

    @Test
    void shouldRoundTripWithoutRepeatingCiphertextOrLeakingThePlaintext() {
        CredentialCipher cipher = cipher(key(1));

        String first = cipher.encrypt(SECRET);

        assertTrue(first.startsWith(CredentialCipher.PREFIX));
        assertFalse(first.contains(SECRET));
        // 相同明文产生相同密文，就能看出两个站点用了同一个密码。
        assertNotEquals(first, cipher.encrypt(SECRET));
        assertEquals(SECRET, cipher.decrypt(first));
    }

    @Test
    void shouldReadLegacyPlaintextWithAndWithoutAKey() {
        assertEquals(SECRET, cipher(key(1)).decrypt(SECRET));
        assertEquals(SECRET, cipher("").decrypt(SECRET));
        assertEquals(SECRET, cipher("").encrypt(SECRET));
    }

    @Test
    void shouldFailLoudlyInsteadOfSendingCiphertextToTheRemoteSite() {
        String stored = cipher(key(1)).encrypt(SECRET);

        assertThrows(BizException.class, () -> cipher("").decrypt(stored));
        assertThrows(BizException.class, () -> cipher(key(2)).decrypt(stored));
        assertThrows(BizException.class, () -> cipher(key(1)).decrypt(CredentialCipher.PREFIX + "AAAA"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not base64!", "c2hvcnQ="})
    void shouldRefuseToStartWithAMalformedKey(String key) {
        assertThrows(IllegalStateException.class, () -> cipher(key));
    }

    private static CredentialCipher cipher(String key) {
        KbProperties properties = new KbProperties();
        properties.getSecurity().setCredentialEncryptionKey(key);
        return new CredentialCipher(properties);
    }

    private static String key(int seed) {
        byte[] raw = new byte[32];
        Arrays.fill(raw, (byte) seed);
        return Base64.getEncoder().encodeToString(raw);
    }
}
