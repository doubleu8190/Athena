package com.athena.session.controller;

import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.session.model.SessionModels.SessionCreateRequest;
import com.athena.session.model.SessionModels.SessionListResponse;
import com.athena.session.model.SessionModels.SessionResponse;
import com.athena.session.model.SessionModels.SessionUpdateRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.athena.session.service.SessionService;

/**
 * 会话目录 HTTP REST 接口（挂载于 /api/v1/sessions）。
 */
@RestController
@RequestMapping("/api/v1/sessions")
@Validated
public class SessionController {

    private final SessionService sessionService;

    public SessionController(SessionService sessionService) {
        this.sessionService = sessionService;
    }

    @PostMapping
    public ResponseEntity<SessionResponse> createSession(
            @Valid @RequestBody(required = false) SessionCreateRequest body,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        SessionResponse created = sessionService.create(auth.user().id(), body);
        return ResponseEntity.created(URI.create("/api/v1/sessions/" + created.id())).body(created);
    }

    @GetMapping
    public SessionListResponse listSessions(
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(name = "page_size", defaultValue = "20") @Min(1) @Max(100) int pageSize,
            @RequestParam(name = "project_id", required = false) @Size(min = 1, max = 64) String projectId,
            @RequestParam(defaultValue = "false") boolean unbound,
            @RequestParam(required = false) @Size(max = 120) String q,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return sessionService.list(auth.user().id(), page, pageSize, projectId, unbound, q);
    }

    @GetMapping("/{session_id}")
    public SessionResponse getSession(
            @PathVariable("session_id") @Size(min = 1, max = 64) String sessionId,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return sessionService.get(auth.user().id(), sessionId);
    }

    @PatchMapping("/{session_id}")
    public SessionResponse updateSession(
            @PathVariable("session_id") @Size(min = 1, max = 64) String sessionId,
            @RequestBody SessionUpdateRequest body,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return sessionService.update(auth.user().id(), sessionId, body);
    }

    @DeleteMapping("/{session_id}")
    public ResponseEntity<Void> deleteSession(
            @PathVariable("session_id") @Size(min = 1, max = 64) String sessionId,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        sessionService.delete(auth.user().id(), sessionId);
        return ResponseEntity.noContent().build();
    }
}
