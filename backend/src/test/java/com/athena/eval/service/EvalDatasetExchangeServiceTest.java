package com.athena.eval.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.eval.EvalIntegrationTestSupport;
import com.athena.eval.enums.EvalApprovalAction;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalGraderRule;
import com.athena.eval.enums.EvalMockStatus;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ApprovalRule;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalCaseModels.ToolMockMatch;
import com.athena.eval.model.EvalCaseModels.ToolMockResponse;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.athena.eval.model.EvalModels.CaseCreateRequest;
import com.athena.eval.model.EvalModels.CaseResponse;
import com.athena.eval.model.EvalModels.DatasetCreateRequest;
import com.athena.eval.model.EvalModels.DatasetResponse;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

class EvalDatasetExchangeServiceTest {

    @Test
    void recruitmentDatasetImportsAndPublishesAllCases() throws Exception {
        String document = Files.readString(Path.of(
                "../mcp_servers/enterprise_recruitment/evals/dataset.json"));
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_exchange_recruitment",
                ctx -> {
                    AuthContext admin = EvalIntegrationTestSupport.seedAdmin(
                            ctx.jdbc(), "usr_ex_recruitment", EvalIntegrationTestSupport.DEFAULT_NOW);
                    for (String[] seed : List.of(
                            new String[] {"mock_recruit_analyst", "U9012"},
                            new String[] {"mock_rd_member", "MOCK005"})) {
                        ctx.jdbc().update(
                                "INSERT INTO users (id, email, display_name, status, role, auth_provider,"
                                        + " employee_no, created_at, updated_at)"
                                        + " VALUES (?, ?, ?, 'active', 'member', 'mock', ?, now(), now())",
                                seed[0], seed[0] + "@mock.athena.local", seed[0], seed[1]);
                    }
                    DatasetResponse dataset = ctx.datasetExchangeService()
                            .importDataset(admin, document, true);
                    List<CaseResponse> cases = ctx.datasetService().listCases(admin, dataset.id()).items();
                    assertEquals(
                            IntStream.rangeClosed(1, 5).mapToObj(i -> "REC-%02d".formatted(i)).toList(),
                            cases.stream().map(CaseResponse::caseKey).toList());
                    assertTrue(cases.stream().allMatch(item ->
                            item.toolMocks().isEmpty() && item.graders().size() == 1
                                    && item.graders().getFirst().isLlmJudge()));
                    assertEquals(5, ctx.datasetService().publishVersion(admin, dataset.id(), null).caseCount());
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"json", "yaml"})
    void exportedDraftCanBeImportedWithExecutionSettings(String format) throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_exchange_roundtrip",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(
                                    ctx.jdbc(), "usr_ex_1", EvalIntegrationTestSupport.DEFAULT_NOW);
                    DatasetResponse createdDs =
                            ctx.datasetService()
                                    .createDataset(
                                            admin,
                                            new DatasetCreateRequest(
                                                    "support_qa",
                                                    "Support QA",
                                                    "Regression suite",
                                                    List.of("smoke")));
                    ToolMockRule toolMock =
                            new ToolMockRule(
                                    "crm_lookup",
                                    new ToolMockMatch(Map.of("order_id", "ORD-1"), null),
                                    new ToolMockResponse(
                                            EvalMockStatus.SUCCESS,
                                            "{\"status\":\"shipped\"}",
                                            null));
                    ApprovalPolicy approvalPolicy =
                            new ApprovalPolicy(
                                    EvalApprovalAction.APPROVE,
                                    "ok",
                                    List.of("confirm"),
                                    List.of(
                                            new ApprovalRule(
                                                    "crm_lookup",
                                                    EvalApprovalAction.APPROVE,
                                                    "allow")));
                    GraderSpec grader =
                            GraderSpec.rule(
                                    "must_contain_shipped",
                                    EvalGraderRule.CONTAINS_KEYWORDS,
                                    Map.of("keywords", List.of("shipped")));
                    ctx.datasetService()
                            .createCase(
                                    admin,
                                    createdDs.id(),
                                    new CaseCreateRequest(
                                            "order_status",
                                            "Check order status",
                                            "orders",
                                            EvalCaseSeverity.CRITICAL,
                                            false,
                                            ContextSetup.EMPTY,
                                            List.of(EvalTurn.user("Where is ORD-1?")),
                                            List.of(toolMock),
                                            approvalPolicy,
                                            List.of(grader),
                                            4));

                    String exported =
                            ctx.datasetExchangeService()
                                    .exportDataset(admin, createdDs.id(), null, format);
                    assertTrue(exported.contains("schema_version"));
                    assertTrue(exported.contains("order_status"));
                    assertTrue(exported.contains("tool_mocks"));

                    DatasetResponse imported =
                            ctx.datasetExchangeService()
                                    .importDataset(admin, exported, "json".equals(format));
                    assertEquals(createdDs.id(), imported.id());

                    List<CaseResponse> cases =
                            ctx.datasetService().listCases(admin, createdDs.id()).items();
                    assertEquals(1, cases.size());
                    CaseResponse saved = cases.getFirst();
                    assertEquals("order_status", saved.caseKey());
                    assertEquals("Check order status", saved.title());
                    assertEquals(EvalCaseSeverity.CRITICAL, saved.severity());
                    assertFalse(saved.enabled());
                    assertEquals(4, saved.sortOrder());
                    assertEquals(List.of(toolMock), saved.toolMocks());
                    assertEquals(approvalPolicy, saved.approvalPolicy());
                    assertEquals(List.of(grader), saved.graders());
                });
    }

    @Test
    void importRejectsOversizedCaseFieldsBeforeAnyDatabaseWrite() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_exchange_oversized",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(
                                    ctx.jdbc(), "usr_ex_2", EvalIntegrationTestSupport.DEFAULT_NOW);
                    String tooLongKey = "k".repeat(129);
                    String tooLongTitle = "t".repeat(256);
                    String tooLongCategory = "c".repeat(65);

                    String oversizedKeyDoc =
                            """
                            {
                              "schema_version": "1.0",
                              "dataset": { "slug": "oversized_ds", "name": "Oversized" },
                              "cases": [
                                { "case_key": "ok_case", "title": "Valid", "turns": [{"role":"user","content":"hi"}] },
                                { "case_key": "%s", "title": "Bad Key", "turns": [{"role":"user","content":"hi"}] }
                              ]
                            }
                            """
                                    .formatted(tooLongKey);
                    DomainException keyEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.datasetExchangeService()
                                                    .importDataset(admin, oversizedKeyDoc, true));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, keyEx.getStatus());
                    assertEquals("eval_case_key_too_long", keyEx.getCode());
                    assertEquals("cases[1]", keyEx.getMemberPath());

                    String oversizedTitleDoc =
                            """
                            {
                              "schema_version": "1.0",
                              "dataset": { "slug": "oversized_ds", "name": "Oversized" },
                              "cases": [
                                { "case_key": "ok_case", "title": "%s", "turns": [{"role":"user","content":"hi"}] }
                              ]
                            }
                            """
                                    .formatted(tooLongTitle);
                    DomainException titleEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.datasetExchangeService()
                                                    .importDataset(admin, oversizedTitleDoc, true));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, titleEx.getStatus());
                    assertEquals("eval_case_title_too_long", titleEx.getCode());
                    assertEquals("cases[0]", titleEx.getMemberPath());

                    String oversizedCatDoc =
                            """
                            {
                              "schema_version": "1.0",
                              "dataset": { "slug": "oversized_ds", "name": "Oversized" },
                              "cases": [
                                { "case_key": "ok_case", "title": "Valid", "category": "%s", "turns": [{"role":"user","content":"hi"}] }
                              ]
                            }
                            """
                                    .formatted(tooLongCategory);
                    DomainException catEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.datasetExchangeService()
                                                    .importDataset(admin, oversizedCatDoc, true));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, catEx.getStatus());
                    assertEquals("eval_case_category_too_long", catEx.getCode());
                    assertEquals("cases[0]", catEx.getMemberPath());

                    Integer dsCount =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM eval_datasets", Integer.class);
                    Integer caseCount =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM eval_case_drafts", Integer.class);
                    assertEquals(0, dsCount);
                    assertEquals(0, caseCount);
                });
    }
}
