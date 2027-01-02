package com.athena.graph.declarative;

import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 声明式内置图定义的幂等初始化服务。
 */
@Service
public class BuiltInGraphBootstrapService {

    private final GraphDefinitionMapper graphDefinitionMapper;
    private final GraphVersionMapper graphVersionMapper;

    public BuiltInGraphBootstrapService(
            GraphDefinitionMapper graphDefinitionMapper,
            GraphVersionMapper graphVersionMapper) {
        this.graphDefinitionMapper = graphDefinitionMapper;
        this.graphVersionMapper = graphVersionMapper;
    }

    /**
     * 若目标 slug 尚未激活版本，则幂等插入内置图定义与初始已发布版本并激活。
     */
    @Transactional(rollbackFor = Exception.class)
    public void ensureBuiltInDeclarativeGraph(BuiltInDeclarativeGraphSpec request) {
        Instant now = Instant.now();
        GraphDefinitionEntity def = graphDefinitionMapper.selectBySlug(request.slug());
        if (def != null
                && def.getActiveVersionId() != null
                && !def.getActiveVersionId().isBlank()) {
            return;
        }
        if (def == null) {
            def = new GraphDefinitionEntity();
            def.setId(request.graphId());
            def.setSlug(request.slug());
            def.setName(request.name());
            def.setDescription(request.description());
            def.setKind(GraphKind.DECLARATIVE);
            def.setActiveVersionId(null);
            def.setCreatedAt(now);
            def.setUpdatedAt(now);
            graphDefinitionMapper.insert(def);
        }

        GraphVersionEntity version = graphVersionMapper.selectById(request.versionId());
        if (version == null) {
            version = new GraphVersionEntity();
            version.setId(request.versionId());
            version.setGraphId(def.getId());
            version.setVersionNo(1);
            version.setSpec(request.spec());
            version.setIrSha256(request.irSha256());
            version.setStatus(GraphVersionStatus.PUBLISHED);
            version.setChangeSummary(request.changeSummary());
            version.setUiLayout(request.uiLayout());
            version.setDiagnostics(List.of());
            version.setPublishedAt(now);
            version.setCreatedAt(now);
            version.setUpdatedAt(now);
            graphVersionMapper.insert(version);
        }

        def.setActiveVersionId(version.getId());
        def.setUpdatedAt(now);
        graphDefinitionMapper.updateById(def);
    }

    /**
     * 待注册的内置声明式图规范。
     */
    public record BuiltInDeclarativeGraphSpec(
            String graphId,
            String slug,
            String name,
            String description,
            String versionId,
            GraphSpec spec,
            String irSha256,
            String changeSummary,
            Map<String, Object> uiLayout) {}
}
