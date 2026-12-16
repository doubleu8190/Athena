package com.athena.memory.controller;

import com.athena.memory.service.MemoryService;
import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.model.PreferenceModels.CreateUserMemoryRequest;
import com.athena.preference.model.PreferenceModels.UpdateUserMemoryRequest;
import com.athena.preference.model.PreferenceModels.UserMemoryListResponse;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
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

/**
 * 个人显式记忆 HTTP REST 接口（挂载于 /api/v1/me/memories）。
 */
@RestController
@RequestMapping("/api/v1/me/memories")
@Validated
public class UserMemoryController {

        private final MemoryService memoryService;

        public UserMemoryController(MemoryService memoryService) {
                this.memoryService = memoryService;
        }

        @GetMapping
        public UserMemoryListResponse listMemories(
                        @RequestParam(value = "scope", required = false) String scope,
                        @RequestParam(value = "project_id", required = false) String projectId,
                        @RequestParam(value = "category", required = false) String category,
                        @RequestParam(value = "pinned", required = false) Boolean pinned,
                        @RequestParam(value = "q", required = false) String query,
                        @RequestParam(value = "page", defaultValue = "1") @Min(1) int page,
                        @RequestParam(value = "page_size", defaultValue = "20") @Min(1) @Max(100) int pageSize,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                return memoryService.listMemories(
                                auth.user().id(), scope, projectId, category, pinned, query, page, pageSize);
        }

        @PostMapping
        public ResponseEntity<UserMemoryResponse> createMemory(
                        @Valid @RequestBody CreateUserMemoryRequest body,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                UserMemoryResponse created = memoryService
                                .saveMemory(
                                                auth.user().id(),
                                                body.content(),
                                                body.scope() != null ? body.scope().value() : null,
                                                body.projectId(),
                                                body.category() != null ? body.category().value() : null,
                                                body.pinned(),
                                                UserMemorySource.MANUAL,
                                                null,
                                                null)
                                .memory();
                return ResponseEntity.created(URI.create("/api/v1/me/memories/" + created.id()))
                                .body(created);
        }

        @PatchMapping("/{memory_id}")
        public UserMemoryResponse updateMemory(
                        @PathVariable("memory_id") @Size(min = 1, max = 64) String memoryId,
                        @Valid @RequestBody UpdateUserMemoryRequest body,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                return memoryService.updateMemory(
                                auth.user().id(),
                                memoryId,
                                body.content(),
                                body.category() != null ? body.category().value() : null,
                                body.pinned());
        }

        @DeleteMapping("/{memory_id}")
        public ResponseEntity<Void> deleteMemory(
                        @PathVariable("memory_id") @Size(min = 1, max = 64) String memoryId,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                memoryService.deleteMemory(auth.user().id(), memoryId);
                return ResponseEntity.noContent().build();
        }
}
