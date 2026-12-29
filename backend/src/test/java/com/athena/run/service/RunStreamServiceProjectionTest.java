package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.athena.graph.runtime.StreamMode;
import com.athena.run.service.RunStreamService.ProjectedFrame;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RunStreamServiceProjectionTest {

    private final RunStreamService service =
            new RunStreamService(null, null, null, null, null, new ObjectMapper(), null);

    @Test
    void projectsTraceNodeLifecycleEventsToUpdatesWithAllowlistedFieldsOnly() {
        Set<StreamMode> userModes = EnumSet.of(StreamMode.MESSAGES, StreamMode.UPDATES);

        ProjectedFrame started =
                service.projectFrameForModes(StreamMode.TRACE, "node_started", Map.of("secret", "x"), userModes);
        assertNotNull(started);
        assertEquals(StreamMode.UPDATES, started.mode());
        assertEquals(Map.of("status", "RUNNING"), started.payload());

        ProjectedFrame failed =
                service.projectFrameForModes(
                        StreamMode.TRACE,
                        "node_failed",
                        Map.of(
                                "status", "FAILED",
                                "duration_ms", 42L,
                                "error_code", "timeout",
                                "internal_stack", "secret"),
                        userModes);
        assertNotNull(failed);
        assertEquals(StreamMode.UPDATES, failed.mode());
        assertEquals(
                Map.of("status", "FAILED", "duration_ms", 42L, "error_code", "timeout"),
                failed.payload());

        assertNull(
                service.projectFrameForModes(
                        StreamMode.TRACE, "custom_debug_event", Map.of("a", 1), userModes));
    }

    @Test
    void keepsTraceModeUnchangedWhenCallerSubscribedToTrace() {
        Set<StreamMode> adminModes = EnumSet.of(StreamMode.TRACE, StreamMode.UPDATES);
        Map<String, Object> payload = Map.of("duration_ms", 10L, "status", "SUCCEEDED");
        ProjectedFrame frame =
                service.projectFrameForModes(StreamMode.TRACE, "node_completed", payload, adminModes);
        assertNotNull(frame);
        assertEquals(StreamMode.TRACE, frame.mode());
        assertEquals(payload, frame.payload());
    }
}
