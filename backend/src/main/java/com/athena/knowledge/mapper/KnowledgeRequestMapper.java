package com.athena.knowledge.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.knowledge.entity.KnowledgeRequestEntity;
import com.athena.knowledge.enums.KnowledgeRequestOperation;

/**
 * 知识库导入幂等请求 Mapper（knowledge_requests）。
 */
@Mapper
public interface KnowledgeRequestMapper {

    /**
     * 按复合主键查询已登记的幂等请求记录。
     */
    @Select("""
            SELECT * FROM knowledge_requests
            WHERE owner_id = #{ownerId}
              AND operation = #{operation}
              AND idempotency_key = #{idempotencyKey}
            """)
    KnowledgeRequestEntity findByKey(
            @Param("ownerId") String ownerId,
            @Param("operation") KnowledgeRequestOperation operation,
            @Param("idempotencyKey") String idempotencyKey);

    /**
     * 写入幂等请求记录。
     */
    @Insert("""
            INSERT INTO knowledge_requests (
                owner_id, operation, idempotency_key, request_fingerprint, document_id, version_id, created_at
            ) VALUES (
                #{ownerId}, #{operation}, #{idempotencyKey}, #{requestFingerprint}, #{documentId}, #{versionId}, #{createdAt}
            )
            """)
    int insertRequest(KnowledgeRequestEntity entity);
}
