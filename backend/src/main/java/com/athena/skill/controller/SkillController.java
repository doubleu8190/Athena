package com.athena.skill.controller;

import com.athena.config.JacksonConfig;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.skill.model.SkillModels.AdminSkillMarkdownCreateRequest;
import com.athena.skill.model.SkillModels.AdminSkillMarkdownVersionRequest;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillConfigurationRequest;
import com.athena.skill.model.SkillModels.SkillExecutionResponse;
import com.athena.skill.model.SkillModels.SkillListResponse;
import com.athena.skill.model.SkillModels.SkillMarkdownParseResponse;
import com.athena.skill.model.SkillModels.SkillPersonalCreateRequest;
import com.athena.skill.model.SkillModels.SkillPersonalToggleRequest;
import com.athena.skill.model.SkillModels.SkillPersonalVersionRequest;
import com.athena.skill.model.SkillModels.SkillVersionListResponse;
import com.athena.skill.model.SkillModels.SkillVersionResponse;
import com.athena.access.model.AccessModels.VisibilityGrantRequestDto;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import com.athena.skill.service.PersonalSkillService;
import com.athena.skill.service.SkillService;

/**
 * Skill 用户目录、个人 Markdown 技能、管理端技能包与执行排查 REST 控制器（21 个端点）。
 */
@RestController
@Validated
public class SkillController {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private final SkillService skillService;
    private final PersonalSkillService personalSkillService;

    public SkillController(SkillService skillService, PersonalSkillService personalSkillService) {
        this.skillService = skillService;
        this.personalSkillService = personalSkillService;
    }

    // =========================================================================
    // 1. 用户可见技能目录 (/api/v1/skills)
    // =========================================================================

    @GetMapping("/api/v1/skills")
    public SkillListResponse listSkills(HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return skillService.userDirectory(auth);
    }

    // =========================================================================
    // 2. 个人 Markdown Skills (/api/v1/me/skills)
    // =========================================================================

    @GetMapping("/api/v1/me/skills")
    public SkillListResponse listPersonalSkills(HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return personalSkillService.listPersonal(auth);
    }

    @PostMapping(
            value = "/api/v1/me/skills/parse",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public SkillMarkdownParseResponse parsePersonalMarkdown(
            HttpServletRequest request, @RequestPart("file") MultipartFile file) {
        AuthPrecheckFilter.requireAuth(request);
        return personalSkillService.parsePersonalDocument(
                file.getOriginalFilename(), readUploadBytes(file));
    }

    @PostMapping("/api/v1/me/skills")
    public ResponseEntity<SkillAdminDetailsResponse> createPersonalSkill(
            HttpServletRequest request,
            @RequestHeader("Idempotency-Key") @Size(min = 1, max = 128) String idempotencyKey,
            @Valid @RequestBody SkillPersonalCreateRequest body) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        SkillAdminDetailsResponse created =
                personalSkillService.createPersonal(auth, body, idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping("/api/v1/me/skills/{skill_id}")
    public SkillAdminDetailsResponse getPersonalSkill(
            HttpServletRequest request, @PathVariable("skill_id") String skillId) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return personalSkillService.getPersonal(auth, skillId);
    }

    @PostMapping("/api/v1/me/skills/{skill_id}/versions")
    public ResponseEntity<SkillAdminDetailsResponse> publishPersonalVersion(
            HttpServletRequest request,
            @PathVariable("skill_id") String skillId,
            @RequestHeader("Idempotency-Key") @Size(min = 1, max = 128) String idempotencyKey,
            @Valid @RequestBody SkillPersonalVersionRequest body) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        SkillAdminDetailsResponse updated =
                personalSkillService.publishPersonalVersion(auth, skillId, body, idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(updated);
    }

    @PatchMapping("/api/v1/me/skills/{skill_id}")
    public SkillAdminDetailsResponse togglePersonalSkill(
            HttpServletRequest request,
            @PathVariable("skill_id") String skillId,
            @Valid @RequestBody SkillPersonalToggleRequest body) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return personalSkillService.togglePersonal(auth, skillId, body);
    }

    @DeleteMapping("/api/v1/me/skills/{skill_id}")
    public ResponseEntity<Void> deletePersonalSkill(
            HttpServletRequest request,
            @PathVariable("skill_id") String skillId,
            @RequestParam("expected_version") @Min(1) int expectedVersion) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        personalSkillService.deletePersonal(auth, skillId, expectedVersion);
        return ResponseEntity.noContent().build();
    }

    // =========================================================================
    // 3. 管理端 Skills (/api/v1/admin/skills)
    // =========================================================================

    @GetMapping("/api/v1/admin/skills")
    public SkillListResponse listAdminSkills(
            HttpServletRequest request,
            @RequestParam(name = "page", defaultValue = "1") @Min(1) int page,
            @RequestParam(name = "page_size", defaultValue = "100") @Min(1) @Max(200) int pageSize) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return skillService.listAdmin(auth, page, pageSize);
    }

    @PostMapping(
            value = "/api/v1/admin/skills/import",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<SkillAdminDetailsResponse> importSkillPackage(
            HttpServletRequest request,
            @RequestHeader("Idempotency-Key") @Size(min = 1, max = 128) String idempotencyKey,
            @RequestPart("package") MultipartFile packageFile,
            @RequestParam(name = "label", required = false) String label,
            @RequestParam(name = "visibility_scope", defaultValue = "company") String visibilityScope,
            @RequestParam(name = "owner_department_id", required = false) String ownerDepartmentId,
            @RequestParam(name = "visibility_grants", required = false) String visibilityGrantsJson) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        List<VisibilityGrantRequestDto> grants = parseGrantsJson(visibilityGrantsJson);
        SkillAdminDetailsResponse created =
                skillService.importPackage(
                        auth,
                        readUploadBytes(packageFile),
                        idempotencyKey,
                        label,
                        visibilityScope,
                        ownerDepartmentId,
                        grants);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PostMapping(
            value = "/api/v1/admin/skills/parse-markdown",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public SkillMarkdownParseResponse parseAdminMarkdown(
            HttpServletRequest request, @RequestPart("file") MultipartFile file) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return skillService.parseAdminMarkdown(
                auth, file.getOriginalFilename(), readUploadBytes(file));
    }

    @PostMapping("/api/v1/admin/skills/markdown")
    public ResponseEntity<SkillAdminDetailsResponse> createAdminMarkdown(
            HttpServletRequest request,
            @RequestHeader("Idempotency-Key") @Size(min = 1, max = 128) String idempotencyKey,
            @Valid @RequestBody AdminSkillMarkdownCreateRequest body) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        SkillAdminDetailsResponse created =
                skillService.createAdminMarkdown(auth, body, idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping("/api/v1/admin/skills/{skill_id}")
    public SkillAdminDetailsResponse getAdminSkill(
            HttpServletRequest request, @PathVariable("skill_id") String skillId) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return skillService.getAdminDetails(auth, skillId);
    }

    @PostMapping(
            value = "/api/v1/admin/skills/{skill_id}/versions",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<SkillAdminDetailsResponse> addAdminPackageVersion(
            HttpServletRequest request,
            @PathVariable("skill_id") String skillId,
            @RequestHeader("Idempotency-Key") @Size(min = 1, max = 128) String idempotencyKey,
            @RequestPart("package") MultipartFile packageFile,
            @RequestParam(name = "label", required = false) String label,
            @RequestParam(name = "activate", defaultValue = "true") boolean activate) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        SkillAdminDetailsResponse updated =
                skillService.addAdminVersion(
                        auth, skillId, readUploadBytes(packageFile), idempotencyKey, label, activate);
        return ResponseEntity.status(HttpStatus.CREATED).body(updated);
    }

    @PostMapping("/api/v1/admin/skills/{skill_id}/versions/markdown")
    public ResponseEntity<SkillAdminDetailsResponse> addAdminMarkdownVersion(
            HttpServletRequest request,
            @PathVariable("skill_id") String skillId,
            @RequestHeader("Idempotency-Key") @Size(min = 1, max = 128) String idempotencyKey,
            @Valid @RequestBody AdminSkillMarkdownVersionRequest body) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        SkillAdminDetailsResponse updated =
                skillService.addAdminMarkdownVersion(auth, skillId, body, idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(updated);
    }

    @GetMapping("/api/v1/admin/skills/{skill_id}/versions")
    public SkillVersionListResponse listAdminVersions(
            HttpServletRequest request,
            @PathVariable("skill_id") String skillId,
            @RequestParam(name = "page", defaultValue = "1") @Min(1) int page,
            @RequestParam(name = "page_size", defaultValue = "20") @Min(1) @Max(100) int pageSize) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return skillService.listVersions(auth, skillId, page, pageSize);
    }

    @GetMapping("/api/v1/admin/skills/{skill_id}/versions/{version_id}")
    public SkillVersionResponse getAdminVersion(
            HttpServletRequest request,
            @PathVariable("skill_id") String skillId,
            @PathVariable("version_id") String versionId) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return skillService.getVersion(auth, skillId, versionId);
    }

    @PatchMapping("/api/v1/admin/skills/{skill_id}")
    public SkillAdminDetailsResponse configureAdminSkill(
            HttpServletRequest request,
            @PathVariable("skill_id") String skillId,
            @Valid @RequestBody SkillConfigurationRequest body) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return skillService.configureSkill(auth, skillId, body);
    }

    @DeleteMapping("/api/v1/admin/skills/{skill_id}")
    public ResponseEntity<Void> deleteAdminSkill(
            HttpServletRequest request,
            @PathVariable("skill_id") String skillId,
            @RequestParam("expected_version") @Min(1) int expectedVersion) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        skillService.deleteAdminSkill(auth, skillId, expectedVersion);
        return ResponseEntity.noContent().build();
    }

    // =========================================================================
    // 4. 执行排查 (/api/v1/admin/skill-executions)
    // =========================================================================

    @GetMapping("/api/v1/admin/skill-executions/{call_id}")
    public SkillExecutionResponse getExecution(
            HttpServletRequest request, @PathVariable("call_id") String callId) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return skillService.getExecution(auth, callId);
    }

    @GetMapping(
            value = "/api/v1/admin/skill-executions/{call_id}/log",
            produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<StreamingResponseBody> getExecutionLog(
            HttpServletRequest request, @PathVariable("call_id") String callId) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        InputStream stream = skillService.openExecutionLog(auth, callId);
        StreamingResponseBody body =
                outputStream -> {
                    try (stream) {
                        stream.transferTo(outputStream);
                    }
                };
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_PLAIN)
                .body(body);
    }

    private static byte[] readUploadBytes(MultipartFile file) {
        if (file == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "upload_empty");
        }
        try {
            return file.getBytes();
        } catch (IOException e) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "file_storage_unavailable");
        }
    }

    private static List<VisibilityGrantRequestDto> parseGrantsJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return JSON_MAPPER.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grants_invalid");
        }
    }
}
