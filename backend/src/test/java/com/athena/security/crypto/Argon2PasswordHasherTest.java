package com.athena.security.crypto;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class Argon2PasswordHasherTest {

    @Test
    void hashAndVerifyWorksAndRejectsCorruptedHash() {
        Argon2PasswordHasher hasher = new Argon2PasswordHasher();
        assertNotNull(hasher.getDummyHash());
        assertTrue(hasher.getDummyHash().startsWith("$argon2id$"));

        String hash = hasher.hashPassword("Athena#2026");
        assertTrue(hasher.verifyPassword("Athena#2026", hash));
        assertFalse(hasher.verifyPassword("wrong-password", hash));
        assertFalse(hasher.verifyPassword("Athena#2026", "not-a-valid-hash"));
    }
}
