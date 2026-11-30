package com.athena.knowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.knowledge.entity.KnowledgeBaseEntity;

/**
 * 知识库目录 Mapper（knowledge_bases）。
 */
@Mapper
public interface KnowledgeBaseMapper extends BaseMapper<KnowledgeBaseEntity> {

    /**
     * 加行锁查询未删除或全部知识库（用于更新/发布并发串行化）。
     */
    @Select("SELECT * FROM knowledge_bases WHERE id = #{id} FOR UPDATE")
    KnowledgeBaseEntity lockById(@Param("id") String id);

    /**
     * 加行锁查询未删除知识库。
     */
    @Select("SELECT * FROM knowledge_bases WHERE id = #{id} AND deleted_time IS NULL FOR UPDATE")
    KnowledgeBaseEntity lockActiveById(@Param("id") String id);
}
