package com.athena.preference.service;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.entity.UserWorkProfileEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.preference.model.PreferenceModels;
import com.athena.preference.model.PreferenceModels.PreferenceContext;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.model.PreferenceModels.UserWorkProfileResponse;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 个人工作偏好与显式记忆应用服务。
 */
@Service
public class PreferenceService {

    private final UserWorkProfileMapper profileMapper;
    private final UserMemoryMapper memoryMapper;
    private final UserMapper userMapper;
    private final Clock clock;

    public PreferenceService(
            UserWorkProfileMapper profileMapper,
            UserMemoryMapper memoryMapper,
            UserMapper userMapper,
            Clock clock) {
        this.profileMapper = profileMapper;
        this.memoryMapper = memoryMapper;
        this.userMapper = userMapper;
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

    /**
     * 读取供主 Run 注入模型上下文的个人偏好与显式记忆快照。
     */
    @SuppressWarnings("null")
    public PreferenceContext getPreferenceContext(String userId) {
        UserWorkProfileEntity profile = profileMapper.selectById(userId);
        String customInstructions = profile != null && profile.getCustomInstructions() != null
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
    public String buildPreferencePromptContext(String userId, int memoryTokenBudget) {
        if (memoryTokenBudget <= 0) {
            throw new IllegalArgumentException("memoryTokenBudget must be positive");
        }
        PreferenceContext context = getPreferenceContext(userId);
        String customInstructions = context.customInstructions() != null ? context.customInstructions().strip() : "";
        List<String> selectedLines = selectMemoryLines(context, memoryTokenBudget);

        String wrappedProfile = PromptBoundarySanitizer.wrapTag(
                PromptBoundarySanitizer.USER_WORK_PROFILE_TAG, customInstructions);
        String wrappedMemories = selectedLines.isEmpty()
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

    private static List<String> selectMemoryLines(
            PreferenceContext context, int memoryTokenBudget) {
        List<String> selectedLines = new ArrayList<>();
        if (!context.memoryEnabled() || context.memories() == null || context.memories().isEmpty()) {
            return selectedLines;
        }
        int usedTokens = 0;
        for (UserMemoryResponse item : context.memories()) {
            String text = item.content() != null ? item.content().strip() : "";
            if (text.isEmpty()) {
                continue;
            }
            String line = "- " + text;
            String candidate = selectedLines.isEmpty() ? line : "\n" + line;
            int tokenCost = estimateTokens(candidate);
            if (usedTokens + tokenCost > memoryTokenBudget) {
                break;
            }
            selectedLines.add(line);
            usedTokens += tokenCost;
        }
        return selectedLines;
    }

    /**
     * 保守估算中英混排文本 Token 数（CJK 字符按约 1.5 token、其余按 0.35 token 估算）。
     */
    static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        double total = 0.0;
        for (int i = 0; i < text.length();) {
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
                row.getSource(),
                row.getCreatedAt(),
                row.getUpdatedAt());
    }
}
