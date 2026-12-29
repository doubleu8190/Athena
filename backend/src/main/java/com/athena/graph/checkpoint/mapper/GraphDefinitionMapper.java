package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface GraphDefinitionMapper extends BaseMapper<GraphDefinitionEntity> {

    @Select("SELECT * FROM graph_definitions WHERE slug = #{slug}")
    GraphDefinitionEntity selectBySlug(@Param("slug") String slug);

    @Select("<script>"
            + "SELECT * FROM graph_definitions "
            + "WHERE archived_at IS NULL "
            + "<if test='kind != null and kind != \"\"'>"
            + "AND kind = #{kind} "
            + "</if>"
            + "<if test='keyword != null and keyword != \"\"'>"
            + "AND (slug ILIKE CONCAT('%', #{keyword}, '%') OR name ILIKE CONCAT('%', #{keyword}, '%')) "
            + "</if>"
            + "ORDER BY updated_at DESC, id DESC "
            + "LIMIT #{limit} OFFSET #{offset}"
            + "</script>")
    List<GraphDefinitionEntity> listDefinitions(
            @Param("kind") String kind,
            @Param("keyword") String keyword,
            @Param("limit") int limit,
            @Param("offset") int offset);

    @Select("SELECT gd.* FROM graph_definitions gd "
            + "JOIN graph_versions gv ON gd.active_version_id = gv.id "
            + "WHERE gd.archived_at IS NULL "
            + "AND gd.kind = 'DECLARATIVE' "
            + "AND gv.status = 'PUBLISHED' "
            + "ORDER BY gd.updated_at DESC, gd.id DESC")
    List<GraphDefinitionEntity> listPublishedDeclarativeDefinitions();

    @Select("<script>"
            + "SELECT COUNT(*) FROM graph_definitions "
            + "WHERE archived_at IS NULL "
            + "<if test='kind != null and kind != \"\"'>"
            + "AND kind = #{kind} "
            + "</if>"
            + "<if test='keyword != null and keyword != \"\"'>"
            + "AND (slug ILIKE CONCAT('%', #{keyword}, '%') OR name ILIKE CONCAT('%', #{keyword}, '%')) "
            + "</if>"
            + "</script>")
    long countDefinitions(@Param("kind") String kind, @Param("keyword") String keyword);
}
