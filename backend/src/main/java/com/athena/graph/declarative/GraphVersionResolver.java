package com.athena.graph.declarative;

import com.athena.graph.declarative.GraphSpecModels.CompileResult;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;

import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
public class GraphVersionResolver {

    private final GraphVersionMapper graphVersionMapper;
    private final DeclarativeGraphCompiler compiler;
    private final ConcurrentHashMap<String, CompiledGraph> codeGraphs = new ConcurrentHashMap<>();
    private final Cache<String, CompiledGraph> immutableCache = Caffeine.newBuilder()
            .maximumSize(512)
            .build();

    @Autowired
    public GraphVersionResolver(
            GraphVersionMapper graphVersionMapper,
            CelExpressionEngine celEngine,
            DeclarativeNodeActionRegistry nodeActionRegistry) {
        this.graphVersionMapper = graphVersionMapper;
        this.compiler = new DeclarativeGraphCompiler(celEngine, nodeActionRegistry);
    }

    public DeclarativeGraphCompiler compiler() {
        return compiler;
    }

    public void registerCodeGraph(CompiledGraph compiledGraph) {
        if (compiledGraph != null) {
            codeGraphs.put(compiledGraph.graphVersionId(), compiledGraph);
        }
    }

    public Optional<CompiledGraph> resolve(String graphVersionOrSlug) {
        return resolveInternal(graphVersionOrSlug, true);
    }

    public Optional<CompiledGraph> resolveByVersionId(String graphVersionId) {
        return resolveInternal(graphVersionId, false);
    }

    /**
     * 根据图版本 ID 解析其所属图定义的 {@code slug}。
     *
     * @param graphVersionId 图版本 ID；为空或空白时直接返回空
     * @return 对应的图定义 {@code slug}；版本不存在、规范缺失或未配置 {@code slug} 时返回 {@link Optional#empty()}
     */
    public Optional<String> resolveGraphSlugByVersionId(@Nullable String graphVersionId) {
        if (graphVersionId == null || graphVersionId.isBlank()) {
            return Optional.empty();
        }
        GraphVersionEntity entity = graphVersionMapper.selectById(graphVersionId.trim());
        if (entity == null || entity.getSpec() == null || entity.getSpec().slug() == null) {
            return Optional.empty();
        }
        String slug = entity.getSpec().slug().trim();
        return slug.isEmpty() ? Optional.empty() : Optional.of(slug);
    }

    private Optional<CompiledGraph> resolveInternal(String graphVersionOrSlug, boolean allowSlugFallback) {
        if (graphVersionOrSlug == null || graphVersionOrSlug.isBlank()) {
            return Optional.empty();
        }
        String key = graphVersionOrSlug.trim();
        CompiledGraph code = codeGraphs.get(key);
        if (code != null) {
            return Optional.of(code);
        }
        CompiledGraph cached = immutableCache.getIfPresent(key);
        if (cached != null) {
            return Optional.of(cached);
        }
        GraphVersionEntity entity = graphVersionMapper.selectById(key);
        if (entity == null && allowSlugFallback) {
            entity = graphVersionMapper.selectLatestPublishedBySlug(key);
        }
        if (entity == null || entity.getSpec() == null) {
            return Optional.empty();
        }
        GraphSpec spec = entity.getSpec();
        CompileResult result = compiler.compile(entity.getId(), spec, GraphReferenceLookup.permissive(), false);
        if (!result.valid() || result.compiledGraph() == null) {
            return Optional.empty();
        }
        if (entity.getStatus() == GraphVersionStatus.PUBLISHED
                || entity.getStatus() == GraphVersionStatus.ARCHIVED) {
            immutableCache.put(entity.getId(), result.compiledGraph());
        }
        return Optional.of(result.compiledGraph());
    }

    public void evict(String graphVersionId) {
        if (graphVersionId != null) {
            immutableCache.invalidate(graphVersionId);
        }
    }
}
