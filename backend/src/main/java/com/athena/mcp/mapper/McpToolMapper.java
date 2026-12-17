package com.athena.mcp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import java.util.List;
import java.util.Map;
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
        List<McpToolEntity> selectActiveByIdsForUpdate(@Param("ids") List<String> ids);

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
}
