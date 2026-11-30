package com.athena.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class IdsTest {

    @Test
    void newIdFormatsPrefixAnd32LowercaseHex() {
        String id = Ids.newId("usr");
        assertTrue(id.startsWith("usr_"));
        assertEquals(36, id.length());
        assertTrue(id.substring(4).matches("[0-9a-f]{32}"));
    }

    @Test
    void newIdWithoutPrefixReturns32Hex() {
        String id = Ids.newId("");
        assertEquals(32, id.length());
        assertTrue(id.matches("[0-9a-f]{32}"));
    }
}
