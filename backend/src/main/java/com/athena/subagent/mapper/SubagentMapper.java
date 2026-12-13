package com.athena.subagent.mapper;

import com.athena.access.enums.VisibilityScope;
import com.athena.subagent.entity.SubagentEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

/**
 * Subagent 配置表 Mapper。
 */
@Mapper
public interface SubagentMapper extends BaseMapper<SubagentEntity> {

    @Select("SELECT * FROM subagents WHERE id = #{id} FOR UPDATE")
    @ResultMap("mybatis-plus_SubagentEntity")
    SubagentEntity selectByIdForUpdate(@Param("id") String id);

    /**
     * 只读查询已启用且未删除的 MCP Server 最小投影，避免 subagent 反向依赖 mcp 模块。
     */
    @Select("SELECT id, name, visibility_scope, owner_department_id "
            + "FROM mcp_servers "
            + "WHERE enabled = TRUE AND deleted_at IS NULL "
            + "ORDER BY name ASC")
    List<EnabledMcpServerRow> selectEnabledMcpServers();

    /**
     * 按 MCP Server ID 集合只读查询其工具目录最小投影。
     */
    @Select({
            "<script>",
            "SELECT id, server_id, function_name, description, requires_approval ",
            "FROM mcp_tools ",
            "WHERE server_id IN ",
            "<foreach collection='serverIds' item='serverId' open='(' separator=',' close=')'>",
            "#{serverId}",
            "</foreach>",
            " ORDER BY function_name ASC",
            "</script>"
    })
    List<McpToolRow> selectMcpToolsByServerIds(@Param("serverIds") List<String> serverIds);

    /**
     * 只读核验非内置工具 ID 是否存在于 mcp_tools 表中。
     */
    @Select({
            "<script>",
            "SELECT id FROM mcp_tools WHERE id IN ",
            "<foreach collection='toolIds' item='toolId' open='(' separator=',' close=')'>",
            "#{toolId}",
            "</foreach>",
            "</script>"
    })
    List<String> selectExistingMcpToolIds(@Param("toolIds") List<String> toolIds);

    class EnabledMcpServerRow {
        private String id;
        private String name;
        private VisibilityScope visibilityScope;
        private String ownerDepartmentId;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public VisibilityScope getVisibilityScope() {
            return visibilityScope;
        }

        public void setVisibilityScope(VisibilityScope visibilityScope) {
            this.visibilityScope = visibilityScope;
        }

        public String getOwnerDepartmentId() {
            return ownerDepartmentId;
        }

        public void setOwnerDepartmentId(String ownerDepartmentId) {
            this.ownerDepartmentId = ownerDepartmentId;
        }
    }

    class McpToolRow {
        private String id;
        private String serverId;
        private String functionName;
        private String description;
        private Boolean requiresApproval;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getServerId() {
            return serverId;
        }

        public void setServerId(String serverId) {
            this.serverId = serverId;
        }

        public String getFunctionName() {
            return functionName;
        }

        public void setFunctionName(String functionName) {
            this.functionName = functionName;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }

        public Boolean getRequiresApproval() {
            return requiresApproval;
        }

        public void setRequiresApproval(Boolean requiresApproval) {
            this.requiresApproval = requiresApproval;
        }
    }
}
