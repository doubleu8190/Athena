package com.athena.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class HashesTest {

    private static final String HELLO_SHA256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";

    @Test
    void sha256Hex_computesConsistentDigestAcrossOverloads() throws Exception {
        byte[] bytes = "hello".getBytes(StandardCharsets.UTF_8);

        assertThat(Hashes.sha256Hex(bytes)).isEqualTo(HELLO_SHA256);
        assertThat(Hashes.sha256Hex("hello")).isEqualTo(HELLO_SHA256);
        try (InputStream in = new ByteArrayInputStream(bytes)) {
            assertThat(Hashes.sha256Hex(in)).isEqualTo(HELLO_SHA256);
        }
    }

    @Test
    void sha256Hex_rejectsNullInputs() {
        assertThatThrownBy(() -> Hashes.sha256Hex((byte[]) null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("data_null");
        assertThatThrownBy(() -> Hashes.sha256Hex((String) null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("text_null");
        assertThatThrownBy(() -> Hashes.sha256Hex((InputStream) null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("input_stream_null");
    }
}
