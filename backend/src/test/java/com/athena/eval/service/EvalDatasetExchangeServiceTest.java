package com.athena.eval.service;


import com.athena.security.enums.UserStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.enums.EvalApprovalAction;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalMockStatus;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.ToolMockResponse;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.athena.eval.model.EvalModels.CaseListResponse;
import com.athena.eval.model.EvalModels.CaseResponse;
import com.athena.eval.model.EvalModels.CaseUpdateRequest;
import com.athena.eval.model.EvalModels.DatasetResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.springframework.http.HttpStatus;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class EvalDatasetExchangeServiceTest {

    @ParameterizedTest
    @ValueSource(strings = {"json", "yaml"})
    void exportedDraftCanBeImportedWithExecutionSettings(String format) {
        EvalDatasetService datasets = mock(EvalDatasetService.class);
        EvalDatasetEntity entity = new EvalDatasetEntity();
        entity.setId("dataset-1");
        entity.setSlug("sample");
        when(datasets.requireDatasetBySlug("sample")).thenReturn(entity);
        AuthContext actor =
                new AuthContext(
                        new AuthUser(
                                "admin",
                                null,
                                null,
                                UserStatus.ACTIVE,
                                UserRole.SUPER_ADMIN,
                                null,
                                null,
                                null,
                                null,
                                null),
                        "session-1");
        when(datasets.getDataset(actor, "dataset-1"))
                .thenReturn(
                        new DatasetResponse(
                                "dataset-1",
                                "sample",
                                "评测集",
                                null,
                                0,
                                true,
                                List.of("smoke"),
                                "admin",
                                null,
                                null));
        List<EvalTurn> turns = List.of(EvalTurn.user("查询工单"));
        List<ToolMockRule> mocks =
                List.of(
                        new ToolMockRule(
                                "ticket_get",
                                null,
                                new ToolMockResponse(EvalMockStatus.SUCCESS, "T-1", null)));
        ApprovalPolicy policy = new ApprovalPolicy(EvalApprovalAction.FAIL, null, List.of(), List.of());
        when(datasets.listCases(actor, "dataset-1"))
                .thenReturn(
                        new CaseListResponse(
                                List.of(
                                        new CaseResponse(
                                                "case-1",
                                                "dataset-1",
                                                "ticket",
                                                "工单",
                                                null,
                                                EvalCaseSeverity.CRITICAL,
                                                false,
                                                ContextSetup.EMPTY,
                                                turns,
                                                mocks,
                                                policy,
                                                List.of(),
                                                null,
                                                4,
                                                null,
                                                null)),
                                1));

        EvalDatasetExchangeService service =
                new EvalDatasetExchangeService(
                        datasets, mock(EvalVersionCaseMapper.class), mock(EvalRunMapper.class));
        String exported = service.exportDataset(actor, "dataset-1", null, format);
        assertThat(exported).contains("schema_version", "case_key", "tool_mocks");
        service.importDataset(actor, exported, format.equals("json"));

        var captured = ArgumentCaptor.forClass(CaseUpdateRequest.class);
        verify(datasets).updateDataset(eq(actor), eq("dataset-1"), any());
        verify(datasets).updateCase(eq(actor), eq("case-1"), captured.capture());
        assertThat(captured.getValue().turns()).isEqualTo(turns);
        assertThat(captured.getValue().toolMocks()).isEqualTo(mocks);
        assertThat(captured.getValue().approvalPolicy()).isEqualTo(policy);
        assertThat(captured.getValue().enabled()).isFalse();
        assertThat(captured.getValue().sortOrder()).isEqualTo(4);
    }

    @Test
    void importRejectsOversizedCaseFieldsBeforeAnyDatabaseWrite() {
        EvalDatasetService datasets = mock(EvalDatasetService.class);
        EvalRunMapper locks = mock(EvalRunMapper.class);
        EvalDatasetExchangeService service =
                new EvalDatasetExchangeService(datasets, mock(EvalVersionCaseMapper.class), locks);
        AuthContext actor =
                new AuthContext(
                        new AuthUser(
                                "admin", null, null, UserStatus.ACTIVE, UserRole.SUPER_ADMIN,
                                null, null, null, null, null),
                        "session-1");

        String longKeyJson =
                """
                {
                  "schema_version": "1.0",
                  "dataset": { "slug": "sample", "name": "评测集" },
                  "cases": [
                    { "case_key": "ok_1", "title": "正常用例" },
                    { "case_key": "%s", "title": "超长 key" }
                  ]
                }
                """.formatted("k".repeat(129));
        assertThatThrownBy(() -> service.importDataset(actor, longKeyJson, true))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> {
                    DomainException de = (DomainException) ex;
                    assertThat(de.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(de.getCode()).isEqualTo("eval_case_key_too_long");
                    assertThat(de.getField()).isEqualTo("case_key");
                    assertThat(de.getMemberPath()).isEqualTo("cases[1]");
                });

        String longTitleJson =
                """
                {
                  "schema_version": "1.0",
                  "dataset": { "slug": "sample", "name": "评测集" },
                  "cases": [
                    { "case_key": "ok_1", "title": "%s" }
                  ]
                }
                """.formatted("t".repeat(256));
        assertThatThrownBy(() -> service.importDataset(actor, longTitleJson, true))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> {
                    DomainException de = (DomainException) ex;
                    assertThat(de.getCode()).isEqualTo("eval_case_title_too_long");
                    assertThat(de.getField()).isEqualTo("title");
                    assertThat(de.getMemberPath()).isEqualTo("cases[0]");
                });

        String longCategoryJson =
                """
                {
                  "schema_version": "1.0",
                  "dataset": { "slug": "sample", "name": "评测集" },
                  "cases": [
                    { "case_key": "ok_1", "title": "正常", "category": "%s" }
                  ]
                }
                """.formatted("c".repeat(65));
        assertThatThrownBy(() -> service.importDataset(actor, longCategoryJson, true))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> {
                    DomainException de = (DomainException) ex;
                    assertThat(de.getCode()).isEqualTo("eval_case_category_too_long");
                    assertThat(de.getField()).isEqualTo("category");
                    assertThat(de.getMemberPath()).isEqualTo("cases[0]");
                });

        verifyNoInteractions(datasets, locks);
    }
}
