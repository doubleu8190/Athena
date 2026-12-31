package com.athena.run.graph;

import com.athena.graph.studio.StudioResourceCatalogPort;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.service.ModelProfileService;
import com.athena.systemprompt.entity.SystemPromptVersionEntity;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import com.athena.tool.runtime.ToolProvider;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** {@link StudioResourceCatalogPort} 的 Athena 默认实现，查询可用的模型配置、系统提示词版本与工具提供方。 */
@Component
public class AthenaStudioResourceCatalogPort implements StudioResourceCatalogPort {

    private final LlmModelProfileVersionMapper modelProfileVersionMapper;
    private final ModelProfileService modelProfileService;
    private final SystemPromptVersionMapper systemPromptVersionMapper;
    private final List<ToolProvider> toolProviders;

    @Autowired
    public AthenaStudioResourceCatalogPort(
            LlmModelProfileVersionMapper modelProfileVersionMapper,
            ModelProfileService modelProfileService,
            SystemPromptVersionMapper systemPromptVersionMapper,
            List<ToolProvider> toolProviders) {
        this.modelProfileVersionMapper = modelProfileVersionMapper;
        this.modelProfileService = modelProfileService;
        this.systemPromptVersionMapper = systemPromptVersionMapper;
        this.toolProviders = toolProviders == null ? List.of() : List.copyOf(toolProviders);
    }

    public AthenaStudioResourceCatalogPort(
            LlmModelProfileVersionMapper modelProfileVersionMapper,
            SystemPromptVersionMapper systemPromptVersionMapper,
            List<ToolProvider> toolProviders) {
        this(modelProfileVersionMapper, null, systemPromptVersionMapper, toolProviders);
    }

    @Override
    public List<Map<String, Object>> listModelProfiles() {
        String defaultProfileId =
                modelProfileService == null
                        ? null
                        : modelProfileService.listUserCatalog().defaultModelId();
        List<LlmModelProfileVersionEntity> profiles =
                modelProfileVersionMapper.selectList(
                        new LambdaQueryWrapper<LlmModelProfileVersionEntity>()
                                .isNull(LlmModelProfileVersionEntity::getDeletedAt)
                                .eq(LlmModelProfileVersionEntity::getEnabled, true)
                                .orderByAsc(LlmModelProfileVersionEntity::getId)
                                .last("LIMIT 100"));
        return profiles.stream()
                .sorted(Comparator.comparing(p -> !p.getId().equals(defaultProfileId)))
                .map(p ->
                        Map.<String, Object>of(
                                "id",
                                p.getId(),
                                "name",
                                p.getName() == null ? p.getId() : p.getName(),
                                "model",
                                p.getModel() == null ? "" : p.getModel(),
                                "is_default",
                                p.getId().equals(defaultProfileId)))
                .toList();
    }

    @Override
    public List<Map<String, Object>> listPromptVersions() {
        List<SystemPromptVersionEntity> prompts =
                systemPromptVersionMapper.selectList(
                        new LambdaQueryWrapper<SystemPromptVersionEntity>()
                                .orderByDesc(SystemPromptVersionEntity::getCreatedAt)
                                .last("LIMIT 100"));
        return prompts.stream()
                .map(p ->
                        Map.<String, Object>of(
                                "id", p.getId(),
                                "kind", p.getKind() == null ? "" : p.getKind().name(),
                                "created_at",
                                        p.getCreatedAt() == null
                                                ? ""
                                                : p.getCreatedAt().toString()))
                .toList();
    }

    @Override
    public List<Map<String, Object>> listTools() {
        if (toolProviders.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (ToolProvider provider : toolProviders) {
            out.add(
                    Map.of(
                            "provider", provider.getClass().getSimpleName(),
                            "tool_kind", provider.getClass().getSimpleName()));
        }
        return out;
    }
}
