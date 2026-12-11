package com.athena.eval.service;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import com.athena.config.JacksonConfig;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseValidator;
import com.athena.eval.model.EvalModels.CaseCreateRequest;
import com.athena.eval.model.EvalModels.CaseResponse;
import com.athena.eval.model.EvalModels.CaseUpdateRequest;
import com.athena.eval.model.EvalModels.DatasetCreateRequest;
import com.athena.eval.model.EvalModels.DatasetResponse;
import com.athena.eval.model.EvalModels.DatasetUpdateRequest;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

@Service
public class EvalDatasetExchangeService {

    private static final ObjectMapper MAPPER = JacksonConfig.sharedSnakeCaseMapper();

    private final EvalDatasetService datasets;
    private final EvalVersionCaseMapper snapshots;
    private final EvalRunMapper locks;

    public EvalDatasetExchangeService(
            EvalDatasetService datasets, EvalVersionCaseMapper snapshots, EvalRunMapper locks) {
        this.datasets = datasets;
        this.snapshots = snapshots;
        this.locks = locks;
    }

    public record DatasetDocument(
            String schemaVersion, DatasetCreateRequest dataset, List<CaseCreateRequest> cases) {
    }

    @Transactional(rollbackFor = Exception.class)
    public DatasetResponse importDataset(AuthContext actor, String document, boolean json) {
        EvalAuthHelper.requireSuperAdmin(actor);
        DatasetDocument parsed;
        try {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            parsed = json
                    ? MAPPER.readValue(document, DatasetDocument.class)
                    : MAPPER.convertValue(
                            new Yaml(new SafeConstructor(options)).load(document),
                            DatasetDocument.class);
        } catch (Exception ex) {
            throw invalidDocument();
        }
        if (parsed == null
                || !"1.0".equals(parsed.schemaVersion())
                || parsed.dataset() == null
                || parsed.dataset().slug() == null
                || parsed.dataset().name() == null
                || parsed.cases() == null) {
            throw invalidDocument();
        }
        Set<String> keys = new HashSet<>();
        for (int i = 0; i < parsed.cases().size(); i++) {
            CaseCreateRequest item = parsed.cases().get(i);
            String memberPath = "cases[" + i + "]";
            if (item == null) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "eval_case_invalid", "cases", memberPath);
            }
            EvalCaseValidator.validateMetadata(
                    item.caseKey(), item.title(), item.category(), memberPath);
            if (!keys.add(item.caseKey().trim())) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "eval_case_key_duplicate",
                        "case_key",
                        memberPath);
            }
        }
        DatasetCreateRequest metadata = parsed.dataset();
        String datasetId;
        try {
            datasetId = datasets.requireDatasetBySlug(metadata.slug().trim().toLowerCase(Locale.ROOT))
                    .getId();
        } catch (DomainException ex) {
            if (ex.getStatus() != HttpStatus.NOT_FOUND) {
                throw ex;
            }
            datasetId = datasets.createDataset(actor, metadata).id();
        }
        locks.lockDataset(datasetId);
        datasets.updateDataset(
                actor,
                datasetId,
                new DatasetUpdateRequest(metadata.name(), metadata.description(), metadata.tags()));
        Map<String, String> existing = datasets.listCases(actor, datasetId).items().stream()
                .collect(Collectors.toMap(CaseResponse::caseKey, CaseResponse::id));
        for (CaseCreateRequest item : parsed.cases()) {
            String caseId = existing.get(item.caseKey().trim());
            if (caseId == null) {
                datasets.createCase(actor, datasetId, item);
            } else {
                datasets.updateCase(
                        actor,
                        caseId,
                        new CaseUpdateRequest(
                                item.caseKey(),
                                item.title(),
                                item.category(),
                                item.severity(),
                                item.enabled(),
                                item.contextSetup(),
                                item.turns(),
                                item.toolMocks(),
                                item.approvalPolicy(),
                                item.graders(),
                                item.sortOrder()));
            }
        }
        return datasets.getDataset(actor, datasetId);
    }

    public String exportDataset(
            AuthContext actor, String datasetId, String versionId, String format) {
        DatasetResponse dataset = datasets.getDataset(actor, datasetId);
        List<CaseCreateRequest> cases;
        if (versionId == null) {
            cases = datasets.listCases(actor, datasetId).items().stream()
                    .map(
                            item -> new CaseCreateRequest(
                                    item.caseKey(),
                                    item.title(),
                                    item.category(),
                                    item.severity(),
                                    item.enabled(),
                                    item.contextSetup(),
                                    item.turns(),
                                    item.toolMocks(),
                                    item.approvalPolicy(),
                                    item.graders(),
                                    item.sortOrder()))
                    .toList();
        } else {
            if (versionId.isBlank()) {
                throw invalidDocument();
            }
            String resolvedId = datasets.resolveVersionForRun(
                    dataset.createdBy(), datasetId, versionId, null)
                    .getId();
            cases = snapshots
                    .selectList(
                            new LambdaQueryWrapper<EvalVersionCaseEntity>()
                                    .eq(EvalVersionCaseEntity::getDatasetVersionId, resolvedId)
                                    .orderByAsc(
                                            EvalVersionCaseEntity::getSortOrder,
                                            EvalVersionCaseEntity::getId))
                    .stream()
                    .map(
                            item -> {
                                EvalCasePayload payload = item.getPayload() != null
                                        ? item.getPayload()
                                        : EvalCasePayload.EMPTY;
                                return new CaseCreateRequest(
                                        payload.caseKey() != null
                                                ? payload.caseKey()
                                                : item.getCaseKey(),
                                        payload.title() != null ? payload.title() : item.getTitle(),
                                        payload.category() != null
                                                ? payload.category()
                                                : item.getCategory(),
                                        payload.severity() != null
                                                ? payload.severity()
                                                : item.getSeverity(),
                                        true,
                                        payload.contextSetup(),
                                        payload.turns(),
                                        payload.toolMocks(),
                                        payload.approvalPolicy(),
                                        payload.graders(),
                                        item.getSortOrder());
                            })
                    .toList();
        }
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("schema_version", "1.0");
        document.put(
                "dataset",
                new DatasetCreateRequest(
                        dataset.slug(), dataset.name(), dataset.description(), dataset.tags()));
        document.put("cases", cases);
        try {
            return switch (format) {
                case "json" -> MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(document);
                case "yaml" -> {
                    DumperOptions dumperOptions = new DumperOptions();
                    dumperOptions.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
                    yield new Yaml(dumperOptions).dump(MAPPER.convertValue(document, Map.class));
                }
                default -> throw invalidDocument();
            };
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("eval_dataset_export_failed", ex);
        }
    }

    private static DomainException invalidDocument() {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_document_invalid");
    }
}
