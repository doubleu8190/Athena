package com.athena.security.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class OriginValidatorTest {

    @Test
    void normalizeOriginHandlesDefaultPortsAndInvalidInputs() {
        assertEquals("https://app.example.com", OriginValidator.normalizeOrigin("HTTPS://App.Example.COM:443/"));
        assertEquals("http://localhost:8000", OriginValidator.normalizeOrigin("http://localhost:8000"));
        assertNull(OriginValidator.normalizeOrigin("https://app.example.com/path"));
        assertNull(OriginValidator.normalizeOrigin("ftp://app.example.com"));
    }

    @Test
    void isOriginAllowedChecksWriteRequests() {
        assertTrue(OriginValidator.isOriginAllowed("GET", "https://evil.com", "http://localhost:8000", null));
        assertTrue(OriginValidator.isOriginAllowed("POST", "http://localhost:8000", "http://localhost:8000", null));
        assertTrue(OriginValidator.isOriginAllowed(
                "POST", "https://athena.corp.com", "http://localhost:8000", "https://athena.corp.com:443"));
        assertFalse(OriginValidator.isOriginAllowed("POST", "https://evil.com", "http://localhost:8000", null));
    }
}
