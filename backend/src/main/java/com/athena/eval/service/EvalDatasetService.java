package com.athena.eval.service;

import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.eval.entity.EvalCaseDraftEntity;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.mapper.EvalCaseDraftMapper;
import com.athena.eval.mapper.EvalDatasetMapper;
import com.athena.eval.mapper.EvalDatasetVersionMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseValidator;
import com.athena.maintenance.service.SessionPurgeService;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.eval.model.EvalModels.CaseCreateRequest;
import com.athena.eval.model.EvalModels.CaseListResponse;
import com.athena.eval.model.EvalModels.CaseResponse;
import com.athena.eval.model.EvalModels.CaseUpdateRequest;
import com.athena.eval.model.EvalModels.DatasetCreateRequest;
import com.athena.eval.model.EvalModels.DatasetListResponse;
import com.athena.eval.model.EvalModels.DatasetPublishRequest;
import com.athena.eval.model.EvalModels.DatasetResponse;
import com.athena.eval.model.EvalModels.DatasetUpdateRequest;
import com.athena.eval.model.EvalModels.DatasetVersionResponse;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 评测集、用例草稿与不可变版本快照管理服务。
 */
@Service
public class EvalDatasetService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{1,126}$");
    private static final Set<String> VALID_SEVERITIES = Set.of("critical", "normal", "smoke");

    private static final ObjectMapper CANONICAL_MAPPER = JacksonConfig.createJsonbMapper()
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final EvalDatasetMapper datasetMapper;
    private final EvalCaseDraftMapper caseDraftMapper;
    private final EvalDatasetVersionMapper versionMapper;
    private final EvalVersionCaseMapper versionCaseMapper;
    private final EvalRunMapper evalRunMapper;
    private final EvalTrialMapper evalTrialMapper;
    private final UserMemoryMapper userMemoryMapper;
    private final SessionMapper sessionMapper;
    private final SessionPurgeService sessionPurgeService;
    private final Clock clock;

    public EvalDatasetService(
            EvalDatasetMapper datasetMapper,
            EvalCaseDraftMapper caseDraftMapper,
            EvalDatasetVersionMapper versionMapper,
            EvalVersionCaseMapper versionCaseMapper,
            Clock clock) {
        this(
                datasetMapper,
                caseDraftMapper,
                versionMapper,
                versionCaseMapper,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                clock);
    }

    @Autowired
    public EvalDatasetService(
            EvalDatasetMapper datasetMapper,
            EvalCaseDraftMapper caseDraftMapper,
            EvalDatasetVersionMapper versionMapper,
            EvalVersionCaseMapper versionCaseMapper,
            Optional<EvalRunMapper> evalRunMapper,
            Optional<EvalTrialMapper> evalTrialMapper,
            Optional<UserMemoryMapper> userMemoryMapper,
            Optional<SessionMapper> sessionMapper,
            Optional<SessionPurgeService> sessionPurgeService,
            Clock clock) {
        this.datasetMapper = datasetMapper;
        this.caseDraftMapper = caseDraftMapper;
        this.versionMapper = versionMapper;
        this.versionCaseMapper = versionCaseMapper;
        this.evalRunMapper = evalRunMapper != null ? evalRunMapper.orElse(null) : null;
        this.evalTrialMapper = evalTrialMapper != null ? evalTrialMapper.orElse(null) : null;
        this.userMemoryMapper = userMemoryMapper != null ? userMemoryMapper.orElse(null) : null;
        this.sessionMapper = sessionMapper != null ? sessionMapper.orElse(null) : null;
        this.sessionPurgeService =
                sessionPurgeService != null ? sessionPurgeService.orElse(null) : null;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @SuppressWarnings("null")
    public DatasetListResponse listDatasets(
            AuthContext actor, int page, int pageSize, String q) {
        EvalAuthHelper.requireSuperAdmin(actor);
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        LambdaQueryWrapper<EvalDatasetEntity> wrapper = new LambdaQueryWrapper<>();
        if (q != null && !q.isBlank()) {
            String trimmed = q.trim();
            wrapper.and(
                    w -> w.apply("name ILIKE {0}", "%" + trimmed + "%")
                            .or()
                            .apply("slug ILIKE {0}", "%" + trimmed + "%"));
        }
        wrapper.orderByDesc(EvalDatasetEntity::getUpdatedAt)
                .orderByDesc(EvalDatasetEntity::getId);

        Page<EvalDatasetEntity> result = datasetMapper.selectPage(new Page<>(page, pageSize), wrapper);
        List<DatasetResponse> items = result.getRecords().stream().map(DatasetResponse::fromEntity).toList();
        return new DatasetListResponse(items, result.getTotal(), page, pageSize);
    }

    public DatasetResponse getDataset(AuthContext actor, String datasetId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        return DatasetResponse.fromEntity(requireDataset(datasetId));
    }

    @SuppressWarnings("null")
    public EvalDatasetEntity requireDatasetBySlug(String slug) {
        if (slug == null || slug.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_slug_invalid");
        }
        EvalDatasetEntity entity = datasetMapper.selectOne(
                new LambdaQueryWrapper<EvalDatasetEntity>()
                        .eq(EvalDatasetEntity::getSlug, slug.trim()));
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_dataset_not_found");
        }
        return entity;
    }

    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public DatasetResponse createDataset(AuthContext actor, DatasetCreateRequest request) {
        String actorId = EvalAuthHelper.requireSuperAdmin(actor);
        if (request == null || request.slug() == null || request.name() == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_invalid");
        }
        String slug = request.slug().trim().toLowerCase();
        String name = request.name().trim();
        if (!SLUG_PATTERN.matcher(slug).matches() || name.isEmpty() || name.length() > 200) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_invalid");
        }
        Long existing = datasetMapper.selectCount(
                new LambdaQueryWrapper<EvalDatasetEntity>()
                        .eq(EvalDatasetEntity::getSlug, slug));
        if (existing != null && existing > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "eval_dataset_slug_exists");
        }

        Instant now = clock.instant();
        EvalDatasetEntity entity = new EvalDatasetEntity();
        entity.setId(Ids.newId("eds"));
        entity.setSlug(slug);
        entity.setName(name);
        entity.setDescription(request.description() != null ? request.description().trim() : null);
        entity.setLatestVersionNo(0);
        entity.setDraftDirty(false);
        entity.setTagsJson(request.tags() != null ? List.copyOf(request.tags()) : List.of());
        entity.setCreatedBy(actorId);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        datasetMapper.insert(entity);
        return DatasetResponse.fromEntity(entity);
    }

    @Transactional(rollbackFor = Exception.class)
    public DatasetResponse updateDataset(
            AuthContext actor, String datasetId, DatasetUpdateRequest request) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalDatasetEntity entity = requireDataset(datasetId);
        if (request == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_invalid");
        }
        if (request.name() != null) {
            String name = request.name().trim();
            if (name.isEmpty() || name.length() > 200) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_invalid");
            }
            entity.setName(name);
        }
        if (request.description() != null) {
            entity.setDescription(request.description().trim());
        }
        if (request.tags() != null) {
            entity.setTagsJson(List.copyOf(request.tags()));
        }
        entity.setUpdatedAt(clock.instant());
        datasetMapper.updateById(entity);
        return DatasetResponse.fromEntity(entity);
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteDataset(AuthContext actor, String datasetId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        requireDataset(datasetId);
        cleanupEvalArtifactsForDataset(datasetId);
        datasetMapper.deleteById(datasetId);
    }

    private void cleanupEvalArtifactsForDataset(String datasetId) {
        if (evalRunMapper == null || evalTrialMapper == null) {
            return;
        }
        List<EvalRunEntity> evalRuns =
                evalRunMapper.selectList(
                        new LambdaQueryWrapper<EvalRunEntity>()
                                .select(EvalRunEntity::getId)
                                .eq(EvalRunEntity::getDatasetId, datasetId));
        if (evalRuns == null || evalRuns.isEmpty()) {
            return;
        }
        List<String> evalRunIds =
                evalRuns.stream().map(EvalRunEntity::getId).filter(Objects::nonNull).toList();
        if (evalRunIds.isEmpty()) {
            return;
        }

        List<EvalTrialEntity> trials =
                evalTrialMapper.selectList(
                        new LambdaQueryWrapper<EvalTrialEntity>()
                                .select(EvalTrialEntity::getId, EvalTrialEntity::getSessionId)
                                .in(EvalTrialEntity::getEvalRunId, evalRunIds));
        if (trials == null || trials.isEmpty()) {
            return;
        }

        List<String> trialIds =
                trials.stream().map(EvalTrialEntity::getId).filter(Objects::nonNull).toList();
        if (userMemoryMapper != null && !trialIds.isEmpty()) {
            userMemoryMapper.delete(
                    new LambdaQueryWrapper<UserMemoryEntity>()
                            .in(UserMemoryEntity::getEvalTrialId, trialIds));
        }

        if (sessionPurgeService != null) {
            Set<String> sessionIds = new LinkedHashSet<>();
            for (EvalTrialEntity trial : trials) {
                if (trial.getSessionId() != null && !trial.getSessionId().isBlank()) {
                    sessionIds.add(trial.getSessionId());
                }
            }
            if (sessionMapper != null && !trialIds.isEmpty()) {
                List<SessionEntity> linkedSessions =
                        sessionMapper.selectList(
                                new LambdaQueryWrapper<SessionEntity>()
                                        .select(SessionEntity::getId)
                                        .eq(SessionEntity::getOrigin, "eval")
                                        .in(SessionEntity::getEvalTrialId, trialIds));
                if (linkedSessions != null) {
                    for (SessionEntity s : linkedSessions) {
                        if (s.getId() != null) {
                            sessionIds.add(s.getId());
                        }
                    }
                }
            }
            if (!sessionIds.isEmpty()) {
                sessionPurgeService.purgeSessionsByIds(List.copyOf(sessionIds));
            }
        }
    }

    @SuppressWarnings("null")
    public CaseListResponse listCases(AuthContext actor, String datasetId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        requireDataset(datasetId);
        List<EvalCaseDraftEntity> rows = caseDraftMapper.selectList(
                new LambdaQueryWrapper<EvalCaseDraftEntity>()
                        .eq(EvalCaseDraftEntity::getDatasetId, datasetId)
                        .orderByAsc(EvalCaseDraftEntity::getSortOrder)
                        .orderByAsc(EvalCaseDraftEntity::getCreatedAt));
        List<CaseResponse> items = rows.stream().map(CaseResponse::fromEntity).toList();
        return new CaseListResponse(items, items.size());
    }

    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public CaseResponse createCase(
            AuthContext actor, String datasetId, CaseCreateRequest request) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalDatasetEntity dataset = requireDataset(datasetId);
        if (request == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_case_invalid");
        }
        EvalCaseValidator.validateMetadata(request.caseKey(), request.title(), request.category(), null);
        String caseKey = request.caseKey().trim();
        Long dup = caseDraftMapper.selectCount(
                new LambdaQueryWrapper<EvalCaseDraftEntity>()
                        .eq(EvalCaseDraftEntity::getDatasetId, datasetId)
                        .eq(EvalCaseDraftEntity::getCaseKey, caseKey));
        if (dup != null && dup > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "eval_case_key_exists");
        }
        String severity = normalizeSeverity(request.severity());
        EvalCaseValidator.validateContextSetup(request.contextSetup());
        EvalCaseValidator.validateTurns(request.turns());
        EvalCaseValidator.validateToolMocks(request.toolMocks());
        EvalCaseValidator.validateApprovalPolicy(request.approvalPolicy());
        EvalCaseValidator.validateGraders(request.graders());
        Instant now = clock.instant();

        EvalCaseDraftEntity entity = new EvalCaseDraftEntity();
        entity.setId(Ids.newId("ecase"));
        entity.setDatasetId(datasetId);
        entity.setCaseKey(caseKey);
        entity.setTitle(request.title().trim());
        entity.setCategory(request.category() != null ? request.category().trim() : null);
        entity.setSeverity(severity);
        entity.setEnabled(request.enabled() != null ? request.enabled() : Boolean.TRUE);
        entity.setContextSetup(
                request.contextSetup() != null ? request.contextSetup() : ContextSetup.EMPTY);
        entity.setTurns(request.turns() != null ? List.copyOf(request.turns()) : List.of());
        entity.setToolMocks(
                request.toolMocks() != null ? List.copyOf(request.toolMocks()) : List.of());
        entity.setApprovalPolicy(
                request.approvalPolicy() != null ? request.approvalPolicy() : ApprovalPolicy.EMPTY);
        entity.setGraders(
                request.graders() != null ? List.copyOf(request.graders()) : List.of());
        entity.setSortOrder(request.sortOrder() != null ? request.sortOrder() : 0);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        caseDraftMapper.insert(entity);

        markDatasetDirty(dataset, now);
        return CaseResponse.fromEntity(entity);
    }

    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public CaseResponse updateCase(
            AuthContext actor, String caseId, CaseUpdateRequest request) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalCaseDraftEntity entity = caseDraftMapper.selectById(caseId);
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_case_not_found");
        }
        if (request == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_case_invalid");
        }
        if (request.caseKey() != null && !request.caseKey().isBlank()) {
            EvalCaseValidator.validateCaseKey(request.caseKey(), null);
            String newKey = request.caseKey().trim();
            if (!newKey.equals(entity.getCaseKey())) {
                Long dup = caseDraftMapper.selectCount(
                        new LambdaQueryWrapper<EvalCaseDraftEntity>()
                                .eq(EvalCaseDraftEntity::getDatasetId, entity.getDatasetId())
                                .eq(EvalCaseDraftEntity::getCaseKey, newKey));
                if (dup != null && dup > 0) {
                    throw new DomainException(HttpStatus.CONFLICT, "eval_case_key_exists");
                }
                entity.setCaseKey(newKey);
            }
        }
        if (request.title() != null && !request.title().isBlank()) {
            EvalCaseValidator.validateTitle(request.title(), null);
            entity.setTitle(request.title().trim());
        }
        if (request.category() != null) {
            EvalCaseValidator.validateCategory(request.category(), null);
            entity.setCategory(request.category().trim());
        }
        if (request.severity() != null) {
            entity.setSeverity(normalizeSeverity(request.severity()));
        }
        if (request.enabled() != null) {
            entity.setEnabled(request.enabled());
        }
        if (request.contextSetup() != null) {
            EvalCaseValidator.validateContextSetup(request.contextSetup());
            entity.setContextSetup(request.contextSetup());
        }
        if (request.turns() != null) {
            EvalCaseValidator.validateTurns(request.turns());
            entity.setTurns(List.copyOf(request.turns()));
        }
        if (request.toolMocks() != null) {
            EvalCaseValidator.validateToolMocks(request.toolMocks());
            entity.setToolMocks(List.copyOf(request.toolMocks()));
        }
        if (request.approvalPolicy() != null) {
            EvalCaseValidator.validateApprovalPolicy(request.approvalPolicy());
            entity.setApprovalPolicy(request.approvalPolicy());
        }
        if (request.graders() != null) {
            EvalCaseValidator.validateGraders(request.graders());
            entity.setGraders(List.copyOf(request.graders()));
        }
        if (request.sortOrder() != null) {
            entity.setSortOrder(request.sortOrder());
        }
        Instant now = clock.instant();
        entity.setUpdatedAt(now);
        caseDraftMapper.updateById(entity);

        EvalDatasetEntity dataset = requireDataset(entity.getDatasetId());
        markDatasetDirty(dataset, now);
        return CaseResponse.fromEntity(entity);
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteCase(AuthContext actor, String caseId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalCaseDraftEntity entity = caseDraftMapper.selectById(caseId);
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_case_not_found");
        }
        caseDraftMapper.deleteById(caseId);
        EvalDatasetEntity dataset = requireDataset(entity.getDatasetId());
        markDatasetDirty(dataset, clock.instant());
    }

    @Transactional(rollbackFor = Exception.class)
    public DatasetVersionResponse publishVersion(
            AuthContext actor, String datasetId, DatasetPublishRequest request) {
        String actorId = EvalAuthHelper.requireSuperAdmin(actor);
        String changelog = request != null ? request.changelog() : null;
        return DatasetVersionResponse.fromEntity(
                publishVersionInternal(actorId, datasetId, changelog));
    }

    /**
     * 内部版本解析：若指定了 datasetVersionId 则直接校验返回；若传入版本号则按版本号查找；
     * 否则若草稿有未发布变更或尚未发布过版本，则自动发布一个新版本。
     */
    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public EvalDatasetVersionEntity resolveVersionForRun(
            String actorId, String datasetId, String datasetVersionId, Integer versionNo) {
        EvalDatasetEntity dataset = requireDataset(datasetId);
        if (datasetVersionId != null && !datasetVersionId.isBlank()) {
            EvalDatasetVersionEntity version = versionMapper.selectById(datasetVersionId.trim());
            if (version == null || !datasetId.equals(version.getDatasetId())) {
                throw new DomainException(
                        HttpStatus.NOT_FOUND, "eval_dataset_version_not_found");
            }
            return version;
        }
        if (versionNo != null) {
            EvalDatasetVersionEntity version = versionMapper.selectOne(
                    new LambdaQueryWrapper<EvalDatasetVersionEntity>()
                            .eq(EvalDatasetVersionEntity::getDatasetId, datasetId)
                            .eq(EvalDatasetVersionEntity::getVersionNo, versionNo));
            if (version == null) {
                throw new DomainException(
                        HttpStatus.NOT_FOUND, "eval_dataset_version_not_found");
            }
            return version;
        }
        if (dataset.getLatestVersionNo() == null
                || dataset.getLatestVersionNo() == 0
                || Boolean.TRUE.equals(dataset.getDraftDirty())) {
            return publishVersionInternal(actorId, datasetId, "自动发布评测运行快照");
        }
        EvalDatasetVersionEntity latest = versionMapper.selectOne(
                new LambdaQueryWrapper<EvalDatasetVersionEntity>()
                        .eq(EvalDatasetVersionEntity::getDatasetId, datasetId)
                        .eq(
                                EvalDatasetVersionEntity::getVersionNo,
                                dataset.getLatestVersionNo()));
        if (latest == null) {
            return publishVersionInternal(actorId, datasetId, "自动发布评测运行快照");
        }
        return latest;
    }

    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public EvalDatasetVersionEntity publishVersionInternal(
            String actorId, String datasetId, String changelog) {
        EvalDatasetEntity dataset = requireDataset(datasetId);
        List<EvalCaseDraftEntity> enabledCases = caseDraftMapper.selectList(
                new LambdaQueryWrapper<EvalCaseDraftEntity>()
                        .eq(EvalCaseDraftEntity::getDatasetId, datasetId)
                        .eq(EvalCaseDraftEntity::getEnabled, true)
                        .orderByAsc(EvalCaseDraftEntity::getSortOrder)
                        .orderByAsc(EvalCaseDraftEntity::getCreatedAt));
        if (enabledCases.isEmpty()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_has_no_enabled_cases");
        }

        int nextVersionNo = (dataset.getLatestVersionNo() != null ? dataset.getLatestVersionNo() : 0) + 1;
        Instant now = clock.instant();
        String versionId = Ids.newId("edv");

        List<EvalCasePayload> payloadsForHash = new ArrayList<>(enabledCases.size());
        List<EvalVersionCaseEntity> frozenCases = new ArrayList<>(enabledCases.size());
        for (EvalCaseDraftEntity draft : enabledCases) {
            EvalCasePayload payload = EvalCasePayload.fromDraft(draft);
            payloadsForHash.add(payload);

            EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
            vc.setId(Ids.newId("evc"));
            vc.setDatasetVersionId(versionId);
            vc.setCaseId(draft.getId());
            vc.setCaseKey(draft.getCaseKey());
            vc.setTitle(draft.getTitle());
            vc.setCategory(draft.getCategory());
            vc.setSeverity(draft.getSeverity());
            vc.setSortOrder(draft.getSortOrder() != null ? draft.getSortOrder() : 0);
            vc.setPayload(payload);
            frozenCases.add(vc);
        }

        String snapshotHash = sha256Canonical(payloadsForHash);
        EvalDatasetVersionEntity version = new EvalDatasetVersionEntity();
        version.setId(versionId);
        version.setDatasetId(datasetId);
        version.setVersionNo(nextVersionNo);
        version.setSnapshotHash(snapshotHash);
        version.setCaseCount(frozenCases.size());
        version.setChangelog(changelog);
        version.setCreatedBy(actorId);
        version.setCreatedAt(now);
        versionMapper.insert(version);

        for (EvalVersionCaseEntity vc : frozenCases) {
            versionCaseMapper.insert(vc);
        }

        dataset.setLatestVersionNo(nextVersionNo);
        dataset.setDraftDirty(false);
        dataset.setUpdatedAt(now);
        datasetMapper.updateById(dataset);

        return version;
    }

    public EvalDatasetEntity requireDataset(String datasetId) {
        if (datasetId == null || datasetId.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_id_invalid");
        }
        EvalDatasetEntity entity = datasetMapper.selectById(datasetId.trim());
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_dataset_not_found");
        }
        return entity;
    }

    public void markDatasetDirtyById(String datasetId, Instant now) {
        EvalDatasetEntity dataset = requireDataset(datasetId);
        markDatasetDirty(dataset, now);
    }

    private void markDatasetDirty(EvalDatasetEntity dataset, Instant now) {
        dataset.setDraftDirty(true);
        dataset.setUpdatedAt(now);
        datasetMapper.updateById(dataset);
    }

    private static String normalizeSeverity(String raw) {
        if (raw == null || raw.isBlank()) {
            return "normal";
        }
        String normalized = raw.trim().toLowerCase();
        if (!VALID_SEVERITIES.contains(normalized)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_case_severity_invalid");
        }
        return normalized;
    }

    private static String sha256Canonical(Object data) {
        try {
            byte[] bytes = CANONICAL_MAPPER.writeValueAsBytes(data);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute eval snapshot hash", ex);
        }
    }
}
