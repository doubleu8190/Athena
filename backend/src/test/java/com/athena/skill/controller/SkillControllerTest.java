package com.athena.skill.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.JacksonConfig;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.skill.SkillIntegrationTestSupport;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;

class SkillControllerTest {

    @Test
    void userDirectoryPersonalAndAdminPackageEndpointsWorkEndToEnd() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_ctrl_core",
                null,
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    AuthContext userAuth =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    AuthContext adminAuth =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, now);
                    SkillIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_1", "计算组", null, now);

                    // 1. 解析个人 Markdown
                    MockMultipartFile mdFile =
                            new MockMultipartFile(
                                    "file",
                                    "note.md",
                                    "text/markdown",
                                    "---\nname: 笔记\ndescription: 整理笔记\n---\n# 正文"
                                            .getBytes(StandardCharsets.UTF_8));
                    ctx.mockMvc()
                            .perform(
                                    multipart("/api/v1/me/skills/parse")
                                            .file(mdFile)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    userAuth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name").value("笔记"));

                    // 2. 创建并查询个人技能，再软删除
                    String createdPersonalJson =
                            ctx.mockMvc()
                                    .perform(
                                            post("/api/v1/me/skills")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            userAuth)
                                                    .header("Idempotency-Key", "idem-1")
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            "{\"name\":\"个人技能\",\"description\":\"描述\",\"guide\":\"# 指南\"}"))
                                    .andExpect(status().isCreated())
                                    .andExpect(jsonPath("$.name").value("个人技能"))
                                    .andReturn()
                                    .getResponse()
                                    .getContentAsString();
                    String personalId =
                            JacksonConfig.sharedJsonMapper()
                                    .readTree(createdPersonalJson)
                                    .get("id")
                                    .asText();

                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/skills")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    userAuth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.items[0].id").value(personalId));

                    ctx.mockMvc()
                            .perform(
                                    delete("/api/v1/me/skills/" + personalId)
                                            .param("expected_version", "1")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    userAuth))
                            .andExpect(status().isNoContent());

                    // 3. 管理端通过 package multipart 字段导入技能包、上传 v2 并配置启用
                    byte[] calcZip =
                            SkillIntegrationTestSupport.buildZip(
                                    Map.of(
                                            "SKILL.md",
                                            """
                                            ---
                                            slug: e2e-calc-skill
                                            name: 计算技能
                                            description: 描述
                                            scripts:
                                              - path: scripts/calc.py
                                                label: 计算
                                                purpose: 执行计算
                                                parameters:
                                                  type: object
                                            ---
                                            # 计算指南
                                            """,
                                            "scripts/calc.py",
                                            "print('ok')\n"));

                    MockMultipartFile importZip =
                            new MockMultipartFile(
                                    "package", "calc.zip", "application/zip", calcZip);
                    String importedJson =
                            ctx.mockMvc()
                                    .perform(
                                            multipart("/api/v1/admin/skills/import")
                                                    .file(importZip)
                                                    .param("visibility_scope", "department")
                                                    .param("owner_department_id", "dept_1")
                                                    .header("Idempotency-Key", "idem-import")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            adminAuth))
                                    .andExpect(status().isCreated())
                                    .andExpect(jsonPath("$.slug").value("e2e-calc-skill"))
                                    .andExpect(jsonPath("$.visibility_scope").value("department"))
                                    .andReturn()
                                    .getResponse()
                                    .getContentAsString();
                    JsonNode importedNode = JacksonConfig.sharedJsonMapper().readTree(importedJson);
                    String pkgSkillId = importedNode.get("id").asText();

                    MockMultipartFile versionZip =
                            new MockMultipartFile(
                                    "package", "calc-v2.zip", "application/zip", calcZip);
                    String v2Json =
                            ctx.mockMvc()
                                    .perform(
                                            multipart("/api/v1/admin/skills/" + pkgSkillId + "/versions")
                                                    .file(versionZip)
                                                    .param("label", "v2")
                                                    .header("Idempotency-Key", "idem-ver")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            adminAuth))
                                    .andExpect(status().isCreated())
                                    .andExpect(jsonPath("$.version").value(2))
                                    .andReturn()
                                    .getResponse()
                                    .getContentAsString();
                    String v2Id =
                            JacksonConfig.sharedJsonMapper()
                                    .readTree(v2Json)
                                    .get("current_version_id")
                                    .asText();

                    ctx.mockMvc()
                            .perform(
                                    patch("/api/v1/admin/skills/" + pkgSkillId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    adminAuth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    """
                                                    {
                                                      "expected_version": 2,
                                                      "current_version_id": "%s",
                                                      "enabled": true,
                                                      "script_requires_approval": true
                                                    }
                                                    """
                                                            .formatted(v2Id)))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.version").value(3))
                            .andExpect(jsonPath("$.script_requires_approval").value(true));

                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/admin/skills/" + pkgSkillId + "/versions")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    adminAuth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.total").value(2));
                });
    }
}
