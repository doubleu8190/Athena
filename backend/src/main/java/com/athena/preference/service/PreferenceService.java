package com.athena.preference.service;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.service.MemoryService;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.model.PreferenceModels.PreferenceContext;
import com.athena.preference.model.PreferenceModels.UserMemoryListResponse;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.model.PreferenceModels.UserWorkProfileResponse;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.entity.UserWorkProfileEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.preference.model.PreferenceModels;
import com.athena.preference.model.UserMemorySource;

/**
 * 个人工作偏好与显式记忆应用服务。
 */
@Service
public class PreferenceService {

    public static final int DEFAULT_MEMORY_TOKEN_BUDGET = 800;

    private final UserWorkProfileMapper profileMapper;
    private final UserMemoryMapper memoryMapper;
    private final UserMapper userMapper;
    private final Clock clock;
    private final MemoryService memoryService;

    public PreferenceService(
            UserWorkProfileMapper profileMapper,
            UserMemoryMapper memoryMapper,
            UserMapper userMapper,
            Clock clock) {
        this(profileMapper, memoryMapper, userMapper, clock, Optional.empty());
    }

    @Autowired
    public PreferenceService(
            UserWorkProfileMapper profileMapper,
            UserMemoryMapper memoryMapper,
            UserMapper userMapper,
            Clock clock,
            Optional<MemoryService> memoryService) {
        this.profileMapper = profileMapper;
        this.memoryMapper = memoryMapper;
        this.userMapper = userMapper;
        this.clock = clock;
        this.memoryService =
                memoryService != null && memoryService.isPresent()
                        ? memoryService.get()
                        : new MemoryService(
                                memoryMapper, profileMapper, userMapper, null, Optional.empty(), clock);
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
        UserEntity lockedUser = userMapper.selectByIdForUpdate(userId);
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
     * 按最近更新时间倒序返回当前用户个人显式记忆与配额上限（兼容旧签名）。
     */
    public UserMemoryListResponse listMemories(String userId) {
        return memoryService.listMemories(userId, null, null, null, null, null, 1, PreferenceModels.MAX_USER_MEMORIES_PER_USER);
    }

    /**
     * 新增一条个人显式记忆（兼容旧签名）。
     */
    @Transactional(rollbackFor = Exception.class)
    public UserMemoryResponse createMemory(String userId, String content, UserMemorySource source) {
        SaveMemoryOutcome outcome =
                memoryService.saveMemory(userId, content, "personal", null, "preference", true, source, null);
        return outcome.memory();
    }

    /**
     * 更新当前用户的一条显式记忆正文（兼容旧签名）。
     */
    @Transactional(rollbackFor = Exception.class)
    public UserMemoryResponse updateMemory(String userId, String memoryId, String content) {
        return memoryService.updateMemory(userId, memoryId, content, null, null);
    }

    /**
     * 删除当前用户的一条显式记忆（兼容旧签名）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void deleteMemory(String userId, String memoryId) {
        memoryService.deleteMemory(userId, memoryId);
    }

    /**
     * 仅渲染个人工作指令（<user_work_profile>），记忆上下文由 MemoryService 独立组装。
     */
    public String buildCustomInstructionsPromptContext(String userId) {
        UserWorkProfileEntity profile = profileMapper.selectById(userId);
        String customInstructions =
                profile != null && profile.getCustomInstructions() != null
                        ? profile.getCustomInstructions().strip()
                        : "";
        if (customInstructions.isEmpty()) {
            return null;
        }
        String wrapped =
                PromptBoundarySanitizer.wrapTag(
                        PromptBoundarySanitizer.USER_WORK_PROFILE_TAG, customInstructions);
        return wrapped.isEmpty() ? null : wrapped;
    }

    /**
     * 读取供主 Run 注入模型上下文的个人偏好与显式记忆快照。
     */
    public PreferenceContext getPreferenceContext(String userId) {
        UserWorkProfileEntity profile = profileMapper.selectById(userId);
        String customInstructions =
                profile != null && profile.getCustomInstructions() != null
                        ? profile.getCustomInstructions()
                        : "";
        boolean memoryEnabled = profile == null || Boolean.TRUE.equals(profile.getMemoryEnabled());
        if (!memoryEnabled) {
            return new PreferenceContext(customInstructions, false, List.of());
        }
        List<UserMemoryEntity> rows = memoryMapper.selectList(
                new LambdaQueryWrapper<UserMemoryEntity>()
                        .eq(UserMemoryEntity::getUserId, userId)
                        .orderByDesc(UserMemoryEntity::getUpdatedAt)
                        .orderByDesc(UserMemoryEntity::getId));
        return new PreferenceContext(
                customInstructions,
                true,
                rows.stream().map(PreferenceService::toMemoryResponse).toList());
    }

    /**
     * 将个人工作偏好与显式备忘记忆渲染为有界上下文块，供 M2 Run 系统提示词注入。
     */
    public String buildPreferencePromptContext(String userId) {
        PreferenceContext context = getPreferenceContext(userId);
        String customInstructions =
                context.customInstructions() != null ? context.customInstructions().strip() : "";

        List<String> selectedLines = new ArrayList<>();
        if (context.memoryEnabled() && context.memories() != null && !context.memories().isEmpty()) {
            int usedTokens = 0;
            for (UserMemoryResponse item : context.memories()) {
                String text = item.content() != null ? item.content().strip() : "";
                if (text.isEmpty()) {
                    continue;
                }
                String line = "- " + text;
                String candidate = selectedLines.isEmpty() ? line : "\n" + line;
                int tokenCost = estimateTokens(candidate);
                if (usedTokens + tokenCost > DEFAULT_MEMORY_TOKEN_BUDGET) {
                    break;
                }
                selectedLines.add(line);
                usedTokens += tokenCost;
            }
        }

        String wrappedProfile =
                PromptBoundarySanitizer.wrapTag(
                        PromptBoundarySanitizer.USER_WORK_PROFILE_TAG, customInstructions);
        String wrappedMemories =
                selectedLines.isEmpty()
                        ? ""
                        : PromptBoundarySanitizer.wrapTag(
                                PromptBoundarySanitizer.USER_EXPLICIT_MEMORIES_TAG,
                                String.join("\n", selectedLines));

        if (wrappedProfile.isEmpty() && wrappedMemories.isEmpty()) {
            return null;
        }

        List<String> sections = new ArrayList<>();
        if (!wrappedProfile.isEmpty()) {
            sections.add(wrappedProfile);
        }
        if (!wrappedMemories.isEmpty()) {
            sections.add(wrappedMemories);
        }
        return String.join("\n\n", sections);
    }

    /**
     * 保守估算中英混排文本 Token 数（CJK 字符按约 1.5 token、其余按 0.35 token 估算）。
     */
    static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        double total = 0.0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                total += 1.5;
            } else {
                total += 0.35;
            }
            i += Character.charCount(cp);
        }
        return Math.max(1, (int) Math.ceil(total));
    }

    private static UserMemoryResponse toMemoryResponse(UserMemoryEntity row) {
        return new UserMemoryResponse(
                row.getId(),
                row.getContent(),
                UserMemorySource.fromValue(row.getSource()),
                row.getCreatedAt(),
                row.getUpdatedAt());
    }
}
