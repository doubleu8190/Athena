package com.athena.run.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class BoundedToolOutputMemoryTest {

    @Test
    void evictsLeastRecentlyUsedEntriesWhenEntryLimitIsReached() {
        BoundedToolOutputMemory memory = new BoundedToolOutputMemory(2, 100);
        memory.put("a", "one");
        memory.put("b", "two");
        assertEquals("one", memory.get("a"));
        memory.put("c", "three");

        assertFalse(memory.containsKey("b"));
        assertEquals("one", memory.get("a"));
        assertEquals("three", memory.get("c"));
        assertEquals(2, memory.size());
    }

    @Test
    void enforcesCharacterBudgetAndSkipsOversizedValues() {
        BoundedToolOutputMemory memory = new BoundedToolOutputMemory(10, 8);
        memory.put("a", "12345");
        memory.put("b", "678");
        memory.put("c", "90");

        assertFalse(memory.containsKey("a"));
        assertTrue(memory.containsKey("b"));
        assertTrue(memory.containsKey("c"));
        assertEquals(5, memory.get("b").length() + memory.get("c").length());

        memory.put("oversized", "x".repeat(9));
        assertFalse(memory.containsKey("oversized"));
        assertEquals("678", memory.putIfAbsent("b", "new"));
        assertEquals("678", memory.get("b"));
    }
}
