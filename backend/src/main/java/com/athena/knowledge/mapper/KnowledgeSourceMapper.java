package com.athena.knowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.knowledge.entity.KnowledgeSourceEntity;

/**
 * 知识库原件来源 Mapper（knowledge_sources）。
 */
@Mapper
public interface KnowledgeSourceMapper extends BaseMapper<KnowledgeSourceEntity> {

    /**
     * 统计指定用户当前占用的知识库原件总字节数。
     */
    @Select("SELECT COALESCE(SUM(size_bytes), 0) FROM knowledge_sources WHERE owner_id = #{ownerId}")
    long sumBytesByOwnerId(@Param("ownerId") String ownerId);

    /**
     * 查询仅被指定文档引用、未被其他文档复用的原件 storage_key（供清理任务回收 MinIO 对象）。
     */
    @Select("""
            SELECT DISTINCT ks.storage_key
            FROM knowledge_sources ks
            JOIN knowledge_document_versions v ON v.source_id = ks.id
            JOIN knowledge_documents d ON d.id = v.document_id
            WHERE d.id = #{documentId}
              AND NOT EXISTS (
                  SELECT 1
                  FROM knowledge_document_versions v2
                  JOIN knowledge_documents d2 ON d2.id = v2.document_id
                  WHERE v2.source_id = ks.id AND d2.id <> #{documentId}
              )
            """)
    List<String> findExclusiveStorageKeysByDocument(@Param("documentId") String documentId);

    /**
     * 查询仅被指定知识库引用、未被其他知识库复用的原件 storage_key。
     */
    @Select("""
            SELECT DISTINCT ks.storage_key
            FROM knowledge_sources ks
            JOIN knowledge_document_versions v ON v.source_id = ks.id
            JOIN knowledge_documents d ON d.id = v.document_id
            WHERE d.knowledge_base_id = #{baseId}
              AND NOT EXISTS (
                  SELECT 1
                  FROM knowledge_document_versions v2
                  JOIN knowledge_documents d2 ON d2.id = v2.document_id
                  WHERE v2.source_id = ks.id AND d2.knowledge_base_id <> #{baseId}
              )
            """)
    List<String> findExclusiveStorageKeysByBase(@Param("baseId") String baseId);
}
