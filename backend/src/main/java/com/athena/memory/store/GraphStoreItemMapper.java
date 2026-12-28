package com.athena.memory.store;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface GraphStoreItemMapper extends BaseMapper<GraphStoreItemEntity> {

        @Insert("INSERT INTO graph_store_items "
                        + "(namespace, namespace_path, item_key, value, search_text, metadata, acl, "
                        + " embedding_ref, version, created_at, updated_at) "
                        + "VALUES ("
                        + " #{namespace,typeHandler=com.athena.config.typehandler.StringArrayTypeHandler}, "
                        + " #{namespacePath}, #{itemKey}, "
                        + " #{value,typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, "
                        + " #{searchText}, "
                        + " #{metadata,typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, "
                        + " #{acl,typeHandler=com.athena.config.typehandler.JsonbTypeHandler}, "
                        + " #{embeddingRef}, 1, clock_timestamp(), clock_timestamp()) "
                        + "ON CONFLICT (namespace_path, item_key) DO UPDATE SET "
                        + " value = EXCLUDED.value, "
                        + " search_text = EXCLUDED.search_text, "
                        + " metadata = EXCLUDED.metadata, "
                        + " acl = EXCLUDED.acl, "
                        + " embedding_ref = EXCLUDED.embedding_ref, "
                        + " version = graph_store_items.version + 1, "
                        + " updated_at = clock_timestamp()")
        int upsertItem(GraphStoreItemEntity entity);

        @Select("SELECT * FROM graph_store_items "
                        + "WHERE namespace_path = #{namespacePath} AND item_key = #{itemKey}")
        @ResultMap("mybatis-plus_GraphStoreItemEntity")
        GraphStoreItemEntity selectByKey(
                        @Param("namespacePath") String namespacePath,
                        @Param("itemKey") String itemKey);

        @Delete("DELETE FROM graph_store_items "
                        + "WHERE namespace_path = #{namespacePath} AND item_key = #{itemKey}")
        int deleteByKey(
                        @Param("namespacePath") String namespacePath,
                        @Param("itemKey") String itemKey);

        @Select("SELECT * FROM graph_store_items "
                        + "WHERE namespace_path = #{prefix} OR namespace_path LIKE #{likePrefix} "
                        + "ORDER BY updated_at DESC, item_key ASC "
                        + "LIMIT #{limit}")
        @ResultMap("mybatis-plus_GraphStoreItemEntity")
        List<GraphStoreItemEntity> selectByNamespacePrefix(
                        @Param("prefix") String prefix,
                        @Param("likePrefix") String likePrefix,
                        @Param("limit") int limit);

        @Select("SELECT * FROM graph_store_items "
                        + "WHERE (namespace_path = #{prefix} OR namespace_path LIKE #{likePrefix}) "
                        + "AND search_text ILIKE #{queryPattern} "
                        + "ORDER BY updated_at DESC, item_key ASC "
                        + "LIMIT #{limit}")
        @ResultMap("mybatis-plus_GraphStoreItemEntity")
        List<GraphStoreItemEntity> searchByPrefixAndQuery(
                        @Param("prefix") String prefix,
                        @Param("likePrefix") String likePrefix,
                        @Param("queryPattern") String queryPattern,
                        @Param("limit") int limit);

        @Select("SELECT * FROM graph_store_items "
                        + "WHERE (namespace_path = #{prefix} OR namespace_path LIKE #{likePrefix}) "
                        + "AND (#{superAdmin} = TRUE "
                        + "  OR LOWER(COALESCE(acl->>'visibility', '')) = 'company' "
                        + "  OR (#{actorId} IS NOT NULL AND acl->>'owner_id' = #{actorId}) "
                        + "  OR (jsonb_typeof(acl->'department_ids') = 'array' AND EXISTS ("
                        + "        SELECT 1 FROM jsonb_array_elements_text(acl->'department_ids') d "
                        + "        WHERE d = ANY(#{departmentIds,typeHandler=com.athena.config.typehandler.StringArrayTypeHandler}))) "
                        + "  OR (jsonb_typeof(acl->'role_ids') = 'array' AND EXISTS ("
                        + "        SELECT 1 FROM jsonb_array_elements_text(acl->'role_ids') r "
                        + "        WHERE r = ANY(#{roles,typeHandler=com.athena.config.typehandler.StringArrayTypeHandler})))) "
                        + "ORDER BY updated_at DESC, item_key ASC "
                        + "LIMIT #{limit}")
        @ResultMap("mybatis-plus_GraphStoreItemEntity")
        List<GraphStoreItemEntity> selectAccessibleByNamespacePrefix(
                        @Param("prefix") String prefix,
                        @Param("likePrefix") String likePrefix,
                        @Param("superAdmin") boolean superAdmin,
                        @Param("actorId") String actorId,
                        @Param("departmentIds") List<String> departmentIds,
                        @Param("roles") List<String> roles,
                        @Param("limit") int limit);

        @Select("SELECT * FROM graph_store_items "
                        + "WHERE (namespace_path = #{prefix} OR namespace_path LIKE #{likePrefix}) "
                        + "AND search_text ILIKE #{queryPattern} "
                        + "AND (#{superAdmin} = TRUE "
                        + "  OR LOWER(COALESCE(acl->>'visibility', '')) = 'company' "
                        + "  OR (#{actorId} IS NOT NULL AND acl->>'owner_id' = #{actorId}) "
                        + "  OR (jsonb_typeof(acl->'department_ids') = 'array' AND EXISTS ("
                        + "        SELECT 1 FROM jsonb_array_elements_text(acl->'department_ids') d "
                        + "        WHERE d = ANY(#{departmentIds,typeHandler=com.athena.config.typehandler.StringArrayTypeHandler}))) "
                        + "  OR (jsonb_typeof(acl->'role_ids') = 'array' AND EXISTS ("
                        + "        SELECT 1 FROM jsonb_array_elements_text(acl->'role_ids') r "
                        + "        WHERE r = ANY(#{roles,typeHandler=com.athena.config.typehandler.StringArrayTypeHandler})))) "
                        + "ORDER BY updated_at DESC, item_key ASC "
                        + "LIMIT #{limit}")
        @ResultMap("mybatis-plus_GraphStoreItemEntity")
        List<GraphStoreItemEntity> searchAccessibleByPrefixAndQuery(
                        @Param("prefix") String prefix,
                        @Param("likePrefix") String likePrefix,
                        @Param("queryPattern") String queryPattern,
                        @Param("superAdmin") boolean superAdmin,
                        @Param("actorId") String actorId,
                        @Param("departmentIds") List<String> departmentIds,
                        @Param("roles") List<String> roles,
                        @Param("limit") int limit);
}
