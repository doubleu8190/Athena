package com.athena.mcp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.athena.mcp.entity.McpToolEntity;

/**
 * MCP 工具表数据访问接口。
 */
@Mapper
public interface McpToolMapper extends BaseMapper<McpToolEntity> {

        @SuppressWarnings("null")
        default McpToolEntity selectByFunctionName(String functionName) {
                return selectOne(Wrappers.<McpToolEntity>lambdaQuery()
                                .eq(McpToolEntity::getFunctionName, functionName));
        }

        /**
         * 加行锁读取所属 Server 未软删除的单个工具。
         */
        @Select("SELECT t.* FROM mcp_tools t "
                        + "JOIN mcp_servers s ON s.id = t.server_id "
                        + "WHERE t.id = #{id} AND s.deleted_at IS NULL "
                        + "FOR UPDATE OF t")
        @ResultMap("mybatis-plus_McpToolEntity")
        McpToolEntity selectActiveByIdForUpdate(@Param("id") String id);

        default List<McpToolEntity> selectActiveByIdsForUpdate(List<String> ids) {
                if (ids == null || ids.isEmpty()) {
                        return List.of();
                }
                return selectActiveByIdsForUpdateInternal(ids);
        }

        /**
         * 按工具 ID 升序加行锁批量读取所属 Server 未软删除的工具，防止并发死锁。
         */
        @Select({
                        "<script>",
                        "SELECT t.* FROM mcp_tools t ",
                        "JOIN mcp_servers s ON s.id = t.server_id ",
                        "WHERE s.deleted_at IS NULL AND t.id IN ",
                        "<foreach collection='ids' item='id' open='(' separator=',' close=')'>",
                        "#{id}",
                        "</foreach>",
                        " ORDER BY t.id FOR UPDATE OF t",
                        "</script>"
        })
        @ResultMap("mybatis-plus_McpToolEntity")
        List<McpToolEntity> selectActiveByIdsForUpdateInternal(@Param("ids") List<String> ids);

        /**
         * 重新发现时仅更新工具发现字段，避免覆盖管理员并发保存的审批开关与展示元信息。
         */
        @Update("UPDATE mcp_tools "
                        + "SET description = #{description}, "
                        + "input_schema = #{inputSchema, "
                        + "typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, "
                        + "output_schema = #{outputSchema, "
                        + "typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, "
                        + "side_effect_level = COALESCE(side_effect_level, 'UNKNOWN') "
                        + "WHERE id = #{id}")
        int updateDiscoveredFields(
                        @Param("id") String id,
                        @Param("description") String description,
                        @Param("inputSchema") Map<String, Object> inputSchema,
                        @Param("outputSchema") Map<String, Object> outputSchema);

        default int updateDiscoveredFieldsBatch(List<McpToolEntity> rows) {
                if (rows == null || rows.isEmpty()) {
                        return 0;
                }
                return updateDiscoveredFieldsBatchInternal(rows);
        }

        @Update({
                        "<script>",
                        "UPDATE mcp_tools AS t SET ",
                        "description = v.description, ",
                        "input_schema = v.input_schema, ",
                        "output_schema = v.output_schema, ",
                        "side_effect_level = COALESCE(t.side_effect_level, 'UNKNOWN') ",
                        "FROM (VALUES ",
                        "<foreach collection='rows' item='row' separator=','>",
                        "(CAST(#{row.id} AS varchar), CAST(#{row.description} AS text), ",
                        "CAST(#{row.inputSchema, typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler} AS jsonb), ",
                        "CAST(#{row.outputSchema, typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler} AS jsonb))",
                        "</foreach>",
                        ") AS v(id, description, input_schema, output_schema) ",
                        "WHERE t.id = v.id",
                        "</script>"
        })
        int updateDiscoveredFieldsBatchInternal(@Param("rows") List<McpToolEntity> rows);

        default int updateApprovalByIds(List<String> ids, boolean requiresApproval) {
                if (ids == null || ids.isEmpty()) {
                        return 0;
                }
                return updateApprovalByIdsInternal(ids, requiresApproval);
        }

        @Update({
                        "<script>",
                        "UPDATE mcp_tools SET requires_approval = #{requiresApproval} ",
                        "WHERE id IN ",
                        "<foreach collection='ids' item='id' open='(' separator=',' close=')'>",
                        "#{id}",
                        "</foreach>",
                        "</script>"
        })
        int updateApprovalByIdsInternal(
                        @Param("ids") List<String> ids,
                        @Param("requiresApproval") boolean requiresApproval);

        default int updateMainAgentBindingByIds(List<String> ids, boolean boundToMainAgent) {
                if (ids == null || ids.isEmpty()) {
                        return 0;
                }
                return updateMainAgentBindingByIdsInternal(ids, boundToMainAgent);
        }

        @Update({
                        "<script>",
                        "UPDATE mcp_tools SET bound_to_main_agent = #{boundToMainAgent} ",
                        "WHERE id IN ",
                        "<foreach collection='ids' item='id' open='(' separator=',' close=')'>",
                        "#{id}",
                        "</foreach>",
                        "</script>"
        })
        int updateMainAgentBindingByIdsInternal(
                        @Param("ids") List<String> ids,
                        @Param("boundToMainAgent") boolean boundToMainAgent);

        default void insertBatch(List<McpToolEntity> rows) {
                if (rows == null || rows.isEmpty()) {
                        return;
                }
                insertBatchInternal(rows);
        }

        /**
         * 批量插入新发现的 MCP 工具。
         */
        @Insert({
                        "<script>",
                        "INSERT INTO mcp_tools (",
                        "id, server_id, remote_name, function_name, description, ",
                        "input_schema, output_schema, requires_approval, bound_to_main_agent, ",
                        "side_effect_level, display_name, approval_summary_template, result_summary_template, ",
                        "parameter_labels, result_labels, created_at",
                        ") VALUES ",
                        "<foreach collection='rows' item='row' separator=','>",
                        "(#{row.id}, #{row.serverId}, #{row.remoteName}, #{row.functionName}, #{row.description}, ",
                        "#{row.inputSchema, typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, ",
                        "#{row.outputSchema, typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, ",
                        "#{row.requiresApproval}, #{row.boundToMainAgent}, #{row.sideEffectLevel}, ",
                        "#{row.displayName}, #{row.approvalSummaryTemplate}, #{row.resultSummaryTemplate}, ",
                        "#{row.parameterLabels, typeHandler=com.athena.config.typehandler.JsonbStringMapTypeHandler}, ",
                        "#{row.resultLabels, typeHandler=com.athena.config.typehandler.JsonbStringMapTypeHandler}, ",
                        "#{row.createdAt})",
                        "</foreach>",
                        "</script>"
        })
        void insertBatchInternal(@Param("rows") List<McpToolEntity> rows);
}
