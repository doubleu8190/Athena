package com.athena.security.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.common.SecretCipherException;
import com.athena.common.enums.SecretPurpose;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SecretCipherExtendedTest {

    @Test
    void fromEnvironment_andSealOpenErrorPaths() {
        String validB64 = Base64.getEncoder().encodeToString(new byte[32]);
        SecretCipher cipher = SecretCipher.fromEncodedKey(validB64, 1);

        assertThatThrownBy(() -> SecretCipher.fromEncodedKey(null, 1)).isInstanceOf(SecretCipherException.class);
        assertThatThrownBy(() -> SecretCipher.fromEncodedKey("not-base64!!!", 1)).isInstanceOf(SecretCipherException.class);
        assertThatThrownBy(() -> SecretCipher.fromEncodedKey(Base64.getEncoder().encodeToString(new byte[16]), 1))
                .isInstanceOf(SecretCipherException.class);

        assertThatThrownBy(() -> cipher.seal(null, SecretPurpose.LLM_PROVIDER_API_KEY, Map.of("k", "v")))
                .isInstanceOf(SecretCipherException.class);
        assertThatThrownBy(() -> cipher.seal("id1", null, Map.of("k", "v")))
                .isInstanceOf(SecretCipherException.class);

        SecretCipher.SealedSecrets sealed = cipher.seal("id1", SecretPurpose.LLM_PROVIDER_API_KEY, Map.of("api_key", "sk-1"));
        assertThat(cipher.open("id1", SecretPurpose.LLM_PROVIDER_API_KEY, sealed.ciphertext(), sealed.nonce(), sealed.keyVersion()))
                .containsEntry("api_key", "sk-1");

        // Wrong owner/entity id -> AAD mismatch -> decryption failure
        assertThatThrownBy(() -> cipher.open("id2", SecretPurpose.LLM_PROVIDER_API_KEY, sealed.ciphertext(), sealed.nonce(), sealed.keyVersion()))
                .isInstanceOf(SecretCipherException.class);

        // Wrong purpose -> AAD mismatch
        assertThatThrownBy(() -> cipher.open("id1", SecretPurpose.HTTP_HEADERS, sealed.ciphertext(), sealed.nonce(), sealed.keyVersion()))
                .isInstanceOf(SecretCipherException.class);

        // Wrong key version
        assertThatThrownBy(() -> cipher.open("id1", SecretPurpose.LLM_PROVIDER_API_KEY, sealed.ciphertext(), sealed.nonce(), 99))
                .isInstanceOf(SecretCipherException.class);

        // Invalid nonce length
        assertThatThrownBy(() -> cipher.open("id1", SecretPurpose.LLM_PROVIDER_API_KEY, sealed.ciphertext(), new byte[4], 1))
                .isInstanceOf(SecretCipherException.class);

        // Null ciphertext
        assertThatThrownBy(() -> cipher.open("id1", SecretPurpose.LLM_PROVIDER_API_KEY, null, sealed.nonce(), 1))
                .isInstanceOf(SecretCipherException.class);
    }
}
