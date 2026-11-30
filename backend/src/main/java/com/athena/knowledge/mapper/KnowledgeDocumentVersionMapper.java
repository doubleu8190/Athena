package com.athena.knowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;

/**
 * 知识库文档版本 Mapper（knowledge_document_versions）。
 */
@Mapper
public interface KnowledgeDocumentVersionMapper extends BaseMapper<KnowledgeDocumentVersionEntity> {

    /**
     * 加行锁查询指定文档的版本记录。
     */
    @Select("""
            SELECT * FROM knowledge_document_versions
            WHERE id = #{versionId} AND document_id = #{documentId}
            FOR UPDATE
            """)
    KnowledgeDocumentVersionEntity lockByIdAndDocumentId(
            @Param("versionId") String versionId, @Param("documentId") String documentId);
}
