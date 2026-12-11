package com.athena.mcp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import com.athena.mcp.entity.McpServerEntity;

/**
 * MCP Server 表数据访问接口。
 */
@Mapper
public interface McpServerMapper extends BaseMapper<McpServerEntity> {

    /**
     * 加行锁读取未软删除的 MCP Server。
     */
    @Select("SELECT * FROM mcp_servers WHERE id = #{id} AND deleted_at IS NULL FOR UPDATE")
    @ResultMap("mybatis-plus_McpServerEntity")
    McpServerEntity selectActiveByIdForUpdate(@Param("id") String id);
}
