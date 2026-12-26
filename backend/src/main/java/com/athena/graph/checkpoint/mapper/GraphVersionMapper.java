package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface GraphVersionMapper extends BaseMapper<GraphVersionEntity> {

    @Select("SELECT * FROM graph_versions "
            + "WHERE graph_id = #{graphId} "
            + "ORDER BY version_no DESC, id DESC")
    @ResultMap("mybatis-plus_GraphVersionEntity")
    List<GraphVersionEntity> listByGraphId(@Param("graphId") String graphId);

    @Select("SELECT * FROM graph_versions "
            + "WHERE graph_id = #{graphId} AND status = 'DRAFT' "
            + "ORDER BY version_no DESC, id DESC LIMIT 1")
    @ResultMap("mybatis-plus_GraphVersionEntity")
    GraphVersionEntity selectLatestDraft(@Param("graphId") String graphId);

    @Select("SELECT * FROM graph_versions "
            + "WHERE graph_id = #{graphId} AND status = 'PUBLISHED' "
            + "ORDER BY version_no DESC, id DESC LIMIT 1")
    @ResultMap("mybatis-plus_GraphVersionEntity")
    GraphVersionEntity selectLatestPublished(@Param("graphId") String graphId);

    @Select("SELECT COALESCE(MAX(version_no), 0) FROM graph_versions WHERE graph_id = #{graphId}")
    int selectMaxVersionNo(@Param("graphId") String graphId);

    @Select("SELECT gv.* FROM graph_versions gv "
            + "JOIN graph_definitions gd ON gd.id = gv.graph_id "
            + "WHERE gd.slug = #{slug} AND gv.status = 'PUBLISHED' "
            + "ORDER BY gv.version_no DESC, gv.id DESC LIMIT 1")
    @ResultMap("mybatis-plus_GraphVersionEntity")
    GraphVersionEntity selectLatestPublishedBySlug(@Param("slug") String slug);
}
