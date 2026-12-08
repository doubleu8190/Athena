package com.athena.knowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.athena.knowledge.entity.KnowledgeJobEntity;

/**
 * 知识库后台任务 Mapper（knowledge_jobs）：支持 FOR UPDATE SKIP LOCKED 抢占、单 owner 并发上限与租约续期。
 */
@Mapper
public interface KnowledgeJobMapper extends BaseMapper<KnowledgeJobEntity> {

    @Insert("""
            INSERT INTO knowledge_jobs(id,owner_id,kind,target_id,state,attempt,fencing_token,next_attempt_at,created_at,updated_at)
            VALUES(#{id},#{ownerId},'reindex',#{targetId},'queued',0,0,#{nextAttemptAt},#{createdAt},#{updatedAt})
            ON CONFLICT(target_id) WHERE kind='reindex' AND state IN ('queued','retry','processing') DO NOTHING
            """)
    int enqueueReindex(KnowledgeJobEntity job);

    /**
     * 查询当前可抢占（待执行、待重试或租约已过期）的任务所属 owner_id 候选列表。
     */
    @Select("""
            SELECT owner_id
            FROM knowledge_jobs
            WHERE (state IN ('queued', 'retry') AND next_attempt_at <= clock_timestamp())
               OR (state = 'processing' AND lease_until <= clock_timestamp())
            ORDER BY next_attempt_at ASC, created_at ASC
            LIMIT 100
            """)
    List<String> findClaimableOwnerIds();

    /**
     * 统计指定 owner 当前持有有效租约的 processing 任务数（用于单 owner 并发控制）。
     */
    @Select("""
            SELECT COUNT(*)
            FROM knowledge_jobs
            WHERE owner_id = #{ownerId}
              AND state = 'processing'
              AND lease_until > clock_timestamp()
            """)
    long countActiveProcessingByOwner(@Param("ownerId") String ownerId);

    /**
     * 使用 PostgreSQL FOR UPDATE SKIP LOCKED 抢占指定 owner 的下一条可执行任务。
     */
    @Select("""
            SELECT *
            FROM knowledge_jobs
            WHERE owner_id = #{ownerId}
              AND (
                  (state IN ('queued', 'retry') AND next_attempt_at <= clock_timestamp())
                  OR (state = 'processing' AND lease_until <= clock_timestamp())
              )
            ORDER BY next_attempt_at ASC, created_at ASC
            FOR UPDATE SKIP LOCKED
            LIMIT 1
            """)
    KnowledgeJobEntity claimNextJobForOwner(@Param("ownerId") String ownerId);

    /**
     * 加行锁读取任务（用于心跳续期、发布与失败状态回写）。
     */
    @Select("SELECT * FROM knowledge_jobs WHERE id = #{id} FOR UPDATE")
    KnowledgeJobEntity lockById(@Param("id") String id);

    /**
     * 基于 fencing_token 原子续租，防止失租 Worker 覆盖新持有者租约。
     */
    @Update("""
            UPDATE knowledge_jobs
            SET lease_until = clock_timestamp() + (#{leaseSeconds} * INTERVAL '1 second'),
                updated_at = clock_timestamp()
            WHERE id = #{jobId}
              AND state = 'processing'
              AND fencing_token = #{fencingToken}
              AND lease_until > clock_timestamp()
            """)
    int renewLease(
            @Param("jobId") String jobId,
            @Param("fencingToken") int fencingToken,
            @Param("leaseSeconds") int leaseSeconds);
}
