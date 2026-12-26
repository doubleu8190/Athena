package com.athena.skill.service;

import com.athena.access.service.ScopedResourceSupport;
import com.athena.security.model.AuthContext;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.model.SkillModels.SkillExecutionResponse;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.io.InputStream;
import java.util.function.BiConsumer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class SkillExecutionLogService {

    private final SkillExecutionMapper executionMapper;
    private final ObjectStorageService objectStorageService;

    @Autowired
    public SkillExecutionLogService(
            SkillExecutionMapper executionMapper,
            ObjectStorageService objectStorageService) {
        this.executionMapper = executionMapper;
        this.objectStorageService = objectStorageService;
    }

    public SkillExecutionResponse getExecution(
            AuthContext actor, String callId, BiConsumer<String, String> skillAccessChecker) {
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        SkillExecutionEntity entity = findExecutionByCallId(actor.user().id(), callId, skillAccessChecker);
        return SkillExecutionResponse.fromEntity(entity);
    }

    public InputStream openExecutionLog(
            AuthContext actor, String callId, BiConsumer<String, String> skillAccessChecker) {
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        SkillExecutionEntity entity = findExecutionByCallId(actor.user().id(), callId, skillAccessChecker);
        if (entity.getLogObjectKey() == null || entity.getLogObjectKey().isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_execution_log_not_found");
        }
        return objectStorageService.getStream(entity.getLogObjectKey());
    }

    @SuppressWarnings("null")
    private SkillExecutionEntity findExecutionByCallId(
            String userId, String callId, BiConsumer<String, String> skillAccessChecker) {
        SkillExecutionEntity execution = executionMapper.selectOne(
                new LambdaQueryWrapper<SkillExecutionEntity>()
                        .eq(SkillExecutionEntity::getToolCallId, callId));
        if (execution == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_execution_not_found");
        }
        // 复用关联 Skill 的管理员可见性边界，防止部门管理员跨部门查看执行日志
        skillAccessChecker.accept(userId, execution.getSkillId());
        return execution;
    }
}
