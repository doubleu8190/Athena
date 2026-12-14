package com.athena.run.worker;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.model.MessageModels;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.org.model.OrgModels.UserDepartmentItem;
import com.athena.org.model.OrgModels.UserOrgMembership;
import com.athena.org.service.OrgService;
import com.athena.preference.service.PreferenceService;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.SessionContextSummaryEntity;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.SkillSnapshotItem;
import com.athena.run.worker.RunExecutionOptions.PromptOptions;
import com.athena.security.enums.UserStatus;
import com.athena.session.entity.SessionEntity;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.service.SkillService;
import com.athena.systemprompt.entity.SystemPromptVersionEntity;
import com.athena.systemprompt.enums.SystemPromptKind;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Run 系统提示与参考上下文装配辅助组件，负责主系统提示、用户身份、技能目录与非系统参考上下文构建。
 */
final class RunPromptContextSupport {

    private static final int MAX_USER_CONTEXT_FIELD_CHARS = 80;
    private static final int MAX_SKILL_NAME_CHARS = 80;
    private static final int MAX_SKILL_DESC_CHARS = 200;

    private final ProjectMapper projectMapper;
    private final SystemPromptVersionMapper systemPromptVersionMapper;
    private final PreferenceService preferenceService;
    private final UserMapper userMapper;
    private final OrgService orgService;
    private final SkillService skillService;

    RunPromptContextSupport(
            ProjectMapper projectMapper,
            SystemPromptVersionMapper systemPromptVersionMapper,
            PreferenceService preferenceService,
            UserMapper userMapper,
            OrgService orgService,
            SkillService skillService) {
        this.projectMapper = projectMapper;
        this.systemPromptVersionMapper = systemPromptVersionMapper;
        this.preferenceService = preferenceService;
        this.userMapper = userMapper;
        this.orgService = orgService;
        this.skillService = skillService;
    }

    String buildSystemPrompt(RunEntity run, SessionEntity session, PromptOptions options) {
        List<String> parts = new ArrayList<>();
        appendMainPromptText(parts, run, options);
        appendCurrentUserContext(parts, run.getOwnerId());
        ProjectEntity project = resolveActiveProject(session);
        appendSkillCatalogContext(parts, run, project, options);
        parts.add(RunContextAssembler.MEMORY_TOOL_GUIDANCE);
        parts.add(RunContextAssembler.SYSTEM_BOUNDARY_NOTICE);
        return String.join("\n\n", parts);
    }

    private void appendMainPromptText(List<String> parts, RunEntity run, PromptOptions options) {
        String text = options.systemPrompt();
        if (text != null) {
            if (!text.isBlank()) {
                parts.add(text.strip());
            }
            return;
        }
        SystemPromptVersionEntity mainPrompt = systemPromptVersionMapper
                .selectByIdAndKind(run.getMainPromptVersionId(), SystemPromptKind.MAIN);
        if (mainPrompt != null && mainPrompt.getContent() != null && !mainPrompt.getContent().isBlank()) {
            parts.add(mainPrompt.getContent().strip());
        }
    }

    String buildReferenceContextMessageText(
            RunEntity run,
            SessionEntity session,
            SessionContextSummaryEntity latestSummary,
            String prebuiltMemoryContext,
            PromptOptions options,
            String omissionNotice) {
        List<String> blocks = new ArrayList<>();
        appendProjectInstructionsBlock(blocks, session, options);
        appendPreferenceBlock(blocks, run.getOwnerId());
        if (prebuiltMemoryContext != null && !prebuiltMemoryContext.isBlank()) {
            blocks.add(prebuiltMemoryContext.strip());
        }
        appendSummaryBlock(blocks, latestSummary);
        if (omissionNotice != null && !omissionNotice.isBlank()) {
            blocks.add(omissionNotice.strip());
        }
        if (blocks.isEmpty()) {
            return null;
        }
        return RunContextAssembler.REFERENCE_CONTEXT_PREFIX
                + "<"
                + PromptBoundarySanitizer.REFERENCE_CONTEXT_TAG
                + ">\n"
                + String.join("\n\n", blocks)
                + "\n</"
                + PromptBoundarySanitizer.REFERENCE_CONTEXT_TAG
                + ">";
    }

    private void appendProjectInstructionsBlock(
            List<String> blocks, SessionEntity session, PromptOptions options) {
        ProjectEntity project = resolveActiveProject(session);
        String instructions = options.projectInstructions() != null
                ? options.projectInstructions()
                : (project == null ? null : project.getInstructions());
        if (instructions == null || instructions.isBlank()) {
            return;
        }
        String wrappedProject = PromptBoundarySanitizer.wrapTag(
                PromptBoundarySanitizer.PROJECT_INSTRUCTIONS_TAG, instructions);
        if (!wrappedProject.isEmpty()) {
            blocks.add(wrappedProject);
        }
    }

    private void appendPreferenceBlock(List<String> blocks, String ownerId) {
        if (ownerId == null) {
            return;
        }
        String customInstructions = preferenceService.buildCustomInstructionsPromptContext(ownerId);
        if (customInstructions != null && !customInstructions.isBlank()) {
            blocks.add(customInstructions.strip());
        }
    }

    private static void appendSummaryBlock(
            List<String> blocks, SessionContextSummaryEntity latestSummary) {
        if (latestSummary == null
                || latestSummary.getContent() == null
                || latestSummary.getContent().isBlank()) {
            return;
        }
        String wrappedSummary = PromptBoundarySanitizer.wrapTag(
                PromptBoundarySanitizer.CONVERSATION_SUMMARY_TAG, latestSummary.getContent());
        if (!wrappedSummary.isEmpty()) {
            blocks.add(wrappedSummary);
        }
    }

    static String buildDynamicRecalledMemoryMessageText(String recalledMemorySection) {
        if (recalledMemorySection == null || recalledMemorySection.isBlank()) {
            return null;
        }
        return RunContextAssembler.REFERENCE_CONTEXT_PREFIX
                + "<"
                + PromptBoundarySanitizer.REFERENCE_CONTEXT_TAG
                + ">\n"
                + recalledMemorySection.strip()
                + "\n</"
                + PromptBoundarySanitizer.REFERENCE_CONTEXT_TAG
                + ">";
    }

    static String extractLatestUserQuery(List<ConversationMessageEntity> history) {
        if (history == null || history.isEmpty()) {
            return null;
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            ConversationMessageEntity msg = history.get(i);
            if (msg.getRole() == ConversationMessageRole.USER) {
                String text = MessageModels.extractText(msg.getParts());
                if (text != null && !text.isBlank()) {
                    return text;
                }
            }
        }
        return null;
    }

    ProjectEntity resolveActiveProject(SessionEntity session) {
        if (session == null || session.getProjectId() == null || session.getProjectId().isBlank()) {
            return null;
        }
        ProjectEntity project = projectMapper.selectById(session.getProjectId());
        if (project == null || project.getDeletedAt() != null) {
            return null;
        }
        return project;
    }

    private void appendCurrentUserContext(List<String> parts, String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            return;
        }
        UserEntity user = userMapper.selectById(ownerId);
        if (user == null || user.getStatus() != UserStatus.ACTIVE || user.getDeletedAt() != null) {
            return;
        }
        StringBuilder sb = new StringBuilder("【当前登录用户】\n");
        String rawDisplayName = user.getDisplayName() != null && !user.getDisplayName().isBlank()
                ? user.getDisplayName()
                : ownerId;
        String displayName = PromptBoundarySanitizer.sanitizeInlineField(
                rawDisplayName, MAX_USER_CONTEXT_FIELD_CHARS);
        sb.append("- 姓名：").append(displayName.isEmpty() ? ownerId : displayName).append("\n");
        appendOptionalUserField(sb, "工号", user.getEmployeeNo());
        appendOptionalUserField(sb, "岗位", user.getJobTitle());
        appendOptionalUserField(sb, "所属部门", resolvePrimaryDepartmentName(ownerId));
        sb.append(
                "说明：操作人、申请人或稽核人身份参数（如 operator_no、auditor_no）由系统在执行时自动绑定当前登录用户，禁止伪造或代填他人工号。");
        parts.add(sb.toString());
    }

    private static void appendOptionalUserField(StringBuilder sb, String label, String rawValue) {
        if (rawValue == null || rawValue.isBlank()) {
            return;
        }
        String sanitized = PromptBoundarySanitizer.sanitizeInlineField(rawValue, MAX_USER_CONTEXT_FIELD_CHARS);
        if (!sanitized.isEmpty()) {
            sb.append("- ").append(label).append("：").append(sanitized).append("\n");
        }
    }

    private String resolvePrimaryDepartmentName(String ownerId) {
        UserOrgMembership membership = orgService.getUserOrgMembership(ownerId);
        if (membership == null
                || membership.departments() == null
                || membership.departments().isEmpty()) {
            return null;
        }
        for (UserDepartmentItem item : membership.departments()) {
            if (item != null && item.primaryDepartment() && item.name() != null && !item.name().isBlank()) {
                return item.name().trim();
            }
        }
        UserDepartmentItem first = membership.departments().get(0);
        return first != null && first.name() != null ? first.name().trim() : null;
    }

    private void appendSkillCatalogContext(
            List<String> parts, RunEntity run, ProjectEntity project, PromptOptions options) {
        Set<String> selectedIds = new LinkedHashSet<>();
        List<SkillSnapshotItem> skills = collectSkillSnapshotItems(run, project, selectedIds);
        if (skills.isEmpty()) {
            return;
        }
        List<SkillSnapshotItem> selectedList = new ArrayList<>();
        List<SkillSnapshotItem> otherList = new ArrayList<>();
        for (SkillSnapshotItem entry : skills) {
            String skillId = entry.skillId() != null ? entry.skillId() : "";
            if (!options.allowsSkill(skillId)) {
                continue;
            }
            if (selectedIds.contains(skillId)) {
                selectedList.add(entry);
            } else {
                otherList.add(entry);
            }
        }
        if (selectedList.isEmpty() && otherList.isEmpty()) {
            return;
        }
        parts.add(formatSkillCatalogBlock(selectedList, otherList));
    }

    private List<SkillSnapshotItem> collectSkillSnapshotItems(
            RunEntity run, ProjectEntity project, Set<String> selectedIds) {
        List<SkillSnapshotItem> skills = new ArrayList<>();
        RunSkillSnapshot snapshot = run.getSkillSnapshot();
        if (snapshot != null && snapshot.skills() != null) {
            addNonBlankIds(selectedIds, snapshot.selectedSkillIds());
            for (SkillSnapshotItem item : snapshot.skills()) {
                if (item != null) {
                    skills.add(item);
                }
            }
            return skills;
        }
        if (run.getOwnerId() == null) {
            return skills;
        }
        if (project != null) {
            addNonBlankIds(selectedIds, project.getDefaultSkillIds());
        }
        for (SkillEntity s : skillService.listEnabledSkillsForUser(run.getOwnerId())) {
            SkillVersionEntity ver = s.getCurrentVersionId() != null
                    ? skillService.getVersionEntity(s.getCurrentVersionId())
                    : null;
            SkillManifest manifest = ver != null ? ver.getManifest() : null;
            String name = manifest != null && !manifest.name().isBlank()
                    ? manifest.name().trim()
                    : s.getSlug();
            String desc = manifest != null ? manifest.description().trim() : "";
            skills.add(new SkillSnapshotItem(s.getId(), s.getSlug(), name, desc, null, null, null, null));
        }
        return skills;
    }

    private static void addNonBlankIds(Set<String> target, List<String> ids) {
        if (ids == null) {
            return;
        }
        for (String id : ids) {
            if (id != null && !id.isBlank()) {
                target.add(id.trim());
            }
        }
    }

    private static String formatSkillCatalogBlock(
            List<SkillSnapshotItem> selectedList, List<SkillSnapshotItem> otherList) {
        StringBuilder sb = new StringBuilder("【可用企业技能】\n");
        if (!selectedList.isEmpty()) {
            sb.append("本次已选 / 项目默认技能：\n");
            appendSkillEntryLines(sb, selectedList);
        }
        if (!otherList.isEmpty()) {
            if (!selectedList.isEmpty()) {
                sb.append("\n");
            }
            sb.append("其他可用技能：\n");
            appendSkillEntryLines(sb, otherList);
        }
        sb.append(
                "\n重要指引：用户使用自然业务语言提问，不会了解内部技能 slug 或脚本路径。"
                        + "只要用户需求匹配上述技能（尤其是项目默认或本次已选技能）的适用场景，"
                        + "请务必先调用 skill_load(slug=...) 加载完整操作规范，"
                        + "并严格按规范读取所需参考文件、调用可执行脚本完成核算"
                        + "（严禁跳过脚本手算，也不要只回复“收到/确认”文字而不发起工具调用）。");
        return sb.toString();
    }

    private static void appendSkillEntryLines(StringBuilder sb, List<SkillSnapshotItem> entries) {
        for (SkillSnapshotItem entry : entries) {
            String slug = PromptBoundarySanitizer.sanitizeInlineField(
                    entry.slug() != null ? entry.slug() : "", MAX_SKILL_NAME_CHARS);
            if (slug.isEmpty()) {
                continue;
            }
            String name = PromptBoundarySanitizer.sanitizeInlineField(
                    entry.name() != null && !entry.name().isBlank() ? entry.name() : slug,
                    MAX_SKILL_NAME_CHARS);
            if (name.isEmpty()) {
                name = slug;
            }
            String desc = PromptBoundarySanitizer.sanitizeInlineField(
                    entry.description() != null ? entry.description() : "", MAX_SKILL_DESC_CHARS);
            sb.append("- ").append(name).append("（slug: ").append(slug).append("）");
            if (!desc.isEmpty()) {
                sb.append(" — ").append(desc);
            }
            sb.append("\n");
        }
    }
}
