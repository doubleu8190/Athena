package com.athena.security.crypto;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.athena.common.SecretCipherException;
import com.athena.common.enums.SecretPurpose;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SecretCipherTest {

    private static final byte[] KEY_32 = new byte[32];

    static {
        for (int i = 0; i < KEY_32.length; i++) {
            KEY_32[i] = (byte) (i + 1);
        }
    }

    @Test
    void sealAndOpenRoundTrip() {
        String encoded = Base64.getEncoder().encodeToString(KEY_32);
        SecretCipher cipher = SecretCipher.fromEncodedKey(encoded, 2);

        SecretCipher.SealedSecrets sealed =
                cipher.seal(
                        "mcp_123",
                        SecretPurpose.HTTP_HEADERS,
                        Map.of("Authorization", "Bearer secret", "X-Env", "prod"));

        assertEquals(12, sealed.nonce().length);
        assertEquals(2, sealed.keyVersion());

        Map<String, String> opened =
                cipher.open(
                        "mcp_123",
                        SecretPurpose.HTTP_HEADERS,
                        sealed.ciphertext(),
                        sealed.nonce(),
                        sealed.keyVersion());
        assertEquals(Map.of("Authorization", "Bearer secret", "X-Env", "prod"), opened);
    }

    @Test
    void openFailsWhenPurposeOrOwnerDiffers() {
        SecretCipher cipher = new SecretCipher(KEY_32, 1);
        SecretCipher.SealedSecrets sealed =
                cipher.seal("prof_1", SecretPurpose.LLM_PROVIDER_API_KEY, Map.of("api_key", "sk-test"));

        SecretCipherException wrongPurpose =
                assertThrows(
                        SecretCipherException.class,
                        () ->
                                cipher.open(
                                        "prof_1",
                                        SecretPurpose.HTTP_HEADERS,
                                        sealed.ciphertext(),
                                        sealed.nonce(),
                                        sealed.keyVersion()));
        assertEquals("mcp_secret_decrypt_failed", wrongPurpose.getCode());

        SecretCipherException wrongOwner =
                assertThrows(
                        SecretCipherException.class,
                        () ->
                                cipher.open(
                                        "prof_2",
                                        SecretPurpose.LLM_PROVIDER_API_KEY,
                                        sealed.ciphertext(),
                                        sealed.nonce(),
                                        sealed.keyVersion()));
        assertEquals("mcp_secret_decrypt_failed", wrongOwner.getCode());
    }

    @Test
    void invalidKeyThrowsExpectedCode() {
        SecretCipherException missing =
                assertThrows(
                        SecretCipherException.class,
                        () -> SecretCipher.fromEncodedKey("", 1));
        assertEquals("mcp_secret_key_missing", missing.getCode());

        SecretCipherException invalid =
                assertThrows(
                        SecretCipherException.class,
                        () -> new SecretCipher(new byte[16], 1));
        assertEquals("mcp_secret_key_invalid", invalid.getCode());
    }
}
