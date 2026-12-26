package com.athena.preference.service;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.org.entity.UserEntity;
import com.athena.org.service.UserLookupService;
import com.athena.preference.entity.UserWorkProfileEntity;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.preference.model.PreferenceModels;
import com.athena.preference.model.PreferenceModels.UserWorkProfileResponse;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 个人工作偏好与显式记忆应用服务。
 */
@Service
public class PreferenceService {

    private final UserWorkProfileMapper profileMapper;
    private final UserLookupService userLookupService;
    private final Clock clock;

    public PreferenceService(
            UserWorkProfileMapper profileMapper,
            UserLookupService userLookupService,
            Clock clock) {
        this.profileMapper = profileMapper;
        this.userLookupService = userLookupService;
        this.clock = clock;
    }

    /**
     * 读取当前用户个人工作偏好；尚无记录时返回默认空指令与开启状态。
     */
    public UserWorkProfileResponse getPreferences(String userId) {
        UserWorkProfileEntity row = profileMapper.selectById(userId);
        if (row == null) {
            return new UserWorkProfileResponse("", true, null);
        }
        return new UserWorkProfileResponse(
                row.getCustomInstructions() != null ? row.getCustomInstructions() : "",
                Boolean.TRUE.equals(row.getMemoryEnabled()),
                row.getUpdatedAt());
    }

    /**
     * 校验并持久化当前用户个人工作偏好与显式记忆开关。
     */
    @Transactional(rollbackFor = Exception.class)
    public UserWorkProfileResponse updatePreferences(
            String userId, String customInstructions, Boolean memoryEnabled) {
        String normalizedInstructions = PreferenceModels.validateCustomInstructions(customInstructions);
        if (memoryEnabled == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_enabled_invalid");
        }
        // 锁定用户行，串行化同一用户的偏好 upsert 与显式记忆并发写入
        UserEntity lockedUser = userLookupService.lockByIdForUpdate(userId);
        if (lockedUser == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "user_not_found");
        }

        Instant now = clock.instant();
        UserWorkProfileEntity existing = profileMapper.selectById(userId);
        if (existing == null) {
            UserWorkProfileEntity created = new UserWorkProfileEntity();
            created.setUserId(userId);
            created.setCustomInstructions(normalizedInstructions);
            created.setMemoryEnabled(memoryEnabled);
            created.setUpdatedAt(now);
            profileMapper.insert(created);
        } else {
            existing.setCustomInstructions(normalizedInstructions);
            existing.setMemoryEnabled(memoryEnabled);
            existing.setUpdatedAt(now);
            profileMapper.updateById(existing);
        }
        return new UserWorkProfileResponse(normalizedInstructions, memoryEnabled, now);
    }

    /**
     * 仅渲染个人工作指令（<user_work_profile>），记忆上下文由 MemoryService 独立组装。
     */
    public String buildCustomInstructionsPromptContext(String userId) {
        UserWorkProfileEntity profile = profileMapper.selectById(userId);
        String customInstructions = profile != null && profile.getCustomInstructions() != null
                ? profile.getCustomInstructions().strip()
                : "";
        if (customInstructions.isEmpty()) {
            return null;
        }
        String wrapped = PromptBoundarySanitizer.wrapTag(
                PromptBoundarySanitizer.USER_WORK_PROFILE_TAG, customInstructions);
        return wrapped.isEmpty() ? null : wrapped;
    }
}
