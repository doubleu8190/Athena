package com.athena.graph.studio;

import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内置声明式图模板目录。
 *
 * <p>启动后从类路径 {@code graph-templates/*.json} 加载标准多智能体工作流模板，并以不可变结构对外提供只读快照。
 */
public final class BuiltInDeclarativeTemplateCatalog {

    private static final String KEY_ID = "id";
    private static final String KEY_SLUG = "slug";
    private static final String KEY_NAME = "name";
    private static final String KEY_DESCRIPTION = "description";
    private static final String KEY_SPEC = "spec";

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static final List<GraphTemplateEntry> TEMPLATES = List.of(
            loadTemplate(new TemplateSource(
                    "tpl_supervisor_map_reduce",
                    "supervisor_map_reduce",
                    "Supervisor Map-Reduce 模板",
                    "协调器拆解任务并扇出给多个专家节点并行分析，最后汇聚生成总结",
                    "graph-templates/supervisor_map_reduce.json")),
            loadTemplate(new TemplateSource(
                    "tpl_swarm_handoff",
                    "swarm_handoff",
                    "Swarm Handoff 模板",
                    "分诊节点按条件路由交接给领域专家与复核专家处理",
                    "graph-templates/swarm_handoff.json")),
            loadTemplate(new TemplateSource(
                    "tpl_plan_and_execute",
                    "plan_and_execute",
                    "Plan-and-Execute 模板",
                    "规划器生成计划后触发人工审阅中断，确认后执行并支持重规划迭代",
                    "graph-templates/plan_and_execute.json")),
            loadTemplate(new TemplateSource(
                    "tpl_actor_critic",
                    "actor_critic",
                    "Actor-Critic 模板",
                    "生成器与评审器闭环迭代，按评审结果或步数上限收敛结束",
                    "graph-templates/actor_critic.json")));

    private BuiltInDeclarativeTemplateCatalog() {
    }

    /**
     * 返回全部内置声明式图模板条目（不可变列表，各条目的 {@code spec} 均已递归只读冻结）。
     *
     * @return 内置模板条目列表
     */
    public static List<GraphTemplateEntry> templates() {
        return TEMPLATES;
    }

    /**
     * 返回供 Studio {@code /catalog} 接口序列化的模板摘要载荷列表。
     *
     * <p>每个条目包含键 {@code id}、{@code slug}、{@code name}、{@code description} 与只读 {@code spec}。
     *
     * @return 不可变模板载荷列表
     */
    public static List<Map<String, Object>> catalogPayload() {
        return TEMPLATES.stream()
                .map(entry -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put(KEY_ID, entry.id());
                    item.put(KEY_SLUG, entry.slug());
                    item.put(KEY_NAME, entry.name());
                    item.put(KEY_DESCRIPTION, entry.description());
                    item.put(KEY_SPEC, entry.spec());
                    return Collections.unmodifiableMap(item);
                })
                .toList();
    }

    private static GraphTemplateEntry loadTemplate(TemplateSource source) {
        ClassLoader classLoader = BuiltInDeclarativeTemplateCatalog.class.getClassLoader();
        try (InputStream in = classLoader.getResourceAsStream(source.resourcePath())) {
            if (in == null) {
                throw new IllegalStateException("未找到内置图模板资源: " + source.resourcePath());
            }
            Map<String, Object> spec = JacksonConfig.sharedJsonMapper().readValue(in, MAP_TYPE);
            return new GraphTemplateEntry(
                    source.id(),
                    source.slug(),
                    source.name(),
                    source.description(),
                    freezeMap(spec));
        } catch (IOException e) {
            throw new IllegalStateException("加载内置图模板失败: " + source.resourcePath(), e);
        }
    }

    private static Map<String, Object> freezeMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), freezeValue(entry.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Object freezeValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            return freezeMap(map);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(freezeValue(item));
            }
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    /**
     * 内置声明式图模板条目。
     *
     * @param id 模板稳定标识
     * @param slug 模板短标识
     * @param name 模板展示名称
     * @param description 模板用途说明
     * @param spec 模板声明式图规范（递归只读）
     */
    public record GraphTemplateEntry(
            String id,
            String slug,
            String name,
            String description,
            Map<String, Object> spec) {
    }

    private record TemplateSource(
            String id,
            String slug,
            String name,
            String description,
            String resourcePath) {
    }
}
