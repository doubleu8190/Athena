package com.athena.eval.worker;

import com.athena.common.Ids;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.model.EvalCaseModels.InitialMemory;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.enums.FileExtractionStatus;
import com.athena.file.enums.SessionFileSource;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.memory.service.MemoryService;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.service.SessionAccessService;
import com.athena.storage.ObjectStorageService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class EvalTrialFixtureManager {

    private static final Logger log = LoggerFactory.getLogger(EvalTrialFixtureManager.class);

    private final SessionAccessService sessionAccessService;
    private final SessionFileMapper sessionFileMapper;
    private final UserMemoryMapper userMemoryMapper;
    private final EvalTrialMapper evalTrialMapper;
    private final ObjectStorageService objectStorageService;
    private final MemoryService memoryService;
    private final Clock clock;

    @Autowired
    public EvalTrialFixtureManager(
            SessionAccessService sessionAccessService,
            SessionFileMapper sessionFileMapper,
            UserMemoryMapper userMemoryMapper,
            EvalTrialMapper evalTrialMapper,
            ObjectStorageService objectStorageService,
            MemoryService memoryService,
            Clock clock) {
        this.sessionAccessService = sessionAccessService;
        this.sessionFileMapper = sessionFileMapper;
        this.userMemoryMapper = userMemoryMapper;
        this.evalTrialMapper = evalTrialMapper;
        this.objectStorageService = objectStorageService;
        this.memoryService = memoryService;
        this.clock = clock;
    }

    public String createEvalSession(
            EvalTrialEntity trial,
            String ownerId,
            String projectId,
            EvalVersionCaseEntity versionCase) {
        Instant now = clock.instant();
        SessionEntity session = new SessionEntity();
        session.setId(Ids.newId("ses"));
        session.setOwnerId(ownerId);
        session.setProjectId(projectId);
        session.setTitle("[EVAL] " + versionCase.getCaseKey());
        session.setOrigin(SessionOrigin.EVAL);
        session.setEvalTrialId(trial.getId());
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        sessionAccessService.insertSession(session);

        trial.setSessionId(session.getId());
        evalTrialMapper.updateById(trial);
        return session.getId();
    }

    public void seedInitialMemories(
            String ownerId,
            String projectId,
            String sessionId,
            String trialId,
            List<InitialMemory> initialMemories) {
        if (initialMemories == null || initialMemories.isEmpty()) {
            return;
        }
        for (InitialMemory mem : initialMemories) {
            if (mem == null || mem.content() == null || mem.content().isBlank()) {
                continue;
            }
            String scope = mem.scope() != null ? mem.scope().value() : MemoryScope.PERSONAL.value();
            memoryService.saveMemory(
                    ownerId,
                    mem.content(),
                    scope,
                    MemoryScope.PROJECT.value().equals(scope) ? projectId : null,
                    mem.category(),
                    mem.pinned(),
                    UserMemorySource.MANUAL,
                    sessionId,
                    trialId);
        }
    }

    public List<String> cloneAttachments(
            String ownerId, String sessionId, String trialId, List<String> attachmentIds) {
        List<String> cloned = new ArrayList<>();
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return cloned;
        }
        for (String srcId : attachmentIds) {
            SessionFileEntity src = sessionFileMapper.selectById(srcId);
            if (src == null) {
                continue;
            }
            String newId = Ids.newId("file");
            String newKey = "eval/" + trialId + "/" + newId + "/" + src.getFilename();
            try (InputStream in = objectStorageService.getStream(src.getObjectKey())) {
                byte[] bytes = in.readAllBytes();
                objectStorageService.putBytes(newKey, bytes, src.getMimeType());
                SessionFileEntity copy = new SessionFileEntity();
                copy.setId(newId);
                copy.setSessionId(sessionId);
                copy.setOwnerId(ownerId);
                copy.setSource(SessionFileSource.UPLOAD);
                copy.setFilename(src.getFilename());
                copy.setLabel(src.getLabel());
                copy.setMimeType(src.getMimeType());
                copy.setSizeBytes(src.getSizeBytes());
                copy.setContentSha256(src.getContentSha256());
                copy.setObjectKey(newKey);
                copy.setExtractionStatus(FileExtractionStatus.NONE);
                copy.setCreatedAt(clock.instant());
                sessionFileMapper.insert(copy);
                cloned.add(newId);
            } catch (Exception e) {
                log.warn("eval_attachment_clone_failed src={} err={}", srcId, e.getMessage());
            }
        }
        return cloned;
    }

    public void cleanupEvalMemories(String trialId) {
        try {
            userMemoryMapper.delete(
                    new LambdaQueryWrapper<UserMemoryEntity>()
                            .eq(UserMemoryEntity::getEvalTrialId, trialId));
        } catch (Exception ignored) {
        }
    }
}
