package com.athena.graph.controller;

import com.athena.run.service.RunStreamService;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/v1/runs")
public class GraphRunStreamController {

    private final RunStreamService runStreamService;

    public GraphRunStreamController(RunStreamService runStreamService) {
        this.runStreamService = runStreamService;
    }

    @GetMapping(value = "/{run_id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> streamRun(
            HttpServletRequest request,
            @PathVariable("run_id") String runId,
            @RequestParam(value = "after_cursor", required = false) String afterCursor,
            @RequestParam(value = "modes", required = false) String modes,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        String resumeCursor = resolveResumeCursor(afterCursor, lastEventId);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        SseEmitter emitter = runStreamService.streamRunById(
                ctx.user().id(), runId, resumeCursor, modes, isSuperAdmin);
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl("no-cache, no-transform");
        headers.set("X-Accel-Buffering", "no");
        return ResponseEntity.ok().headers(headers).body(emitter);
    }

    private static String resolveResumeCursor(String afterCursor, String lastEventId) {
        if (afterCursor != null && !afterCursor.isBlank()) {
            return afterCursor.trim();
        }
        if (lastEventId != null && !lastEventId.isBlank()) {
            return lastEventId.trim();
        }
        return null;
    }
}
