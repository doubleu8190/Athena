package com.athena.knowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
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
            INSERT INTO knowledge_jobs(id,owner_id,kind,target_id,status,attempt_count,execution_epoch,next_attempt_at,created_at,updated_at)
            VALUES(#{id},#{ownerId},'reindex',#{targetId},'queued',0,0,#{nextAttemptAt},#{createdAt},#{updatedAt})
            ON CONFLICT(target_id) WHERE kind='reindex' AND status IN ('queued','retry','processing') DO NOTHING
            """)
    int enqueueReindex(KnowledgeJobEntity job);

    /**
     * 查询当前可抢占（待执行、待重试或租约已过期）的任务所属 owner_id 候选列表。
     */
    @Select("""
            SELECT j.owner_id
            FROM knowledge_jobs j
            WHERE (
                (j.status IN ('queued', 'retry') AND j.next_attempt_at <= clock_timestamp())
                OR (j.status = 'processing' AND j.lease_expires_at <= clock_timestamp())
            )
              AND NOT (
                  j.kind IN ('ingest', 'reindex')
                  AND EXISTS (
                      SELECT 1
                      FROM knowledge_jobs c
                      WHERE c.kind = 'index_cleanup'
                        AND c.target_id = 'ver:' || j.target_id
                        AND c.status IN ('queued', 'retry', 'processing')
                  )
              )
            ORDER BY j.next_attempt_at ASC, j.created_at ASC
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
              AND status = 'processing'
              AND lease_expires_at > clock_timestamp()
            """)
    long countActiveProcessingByOwner(@Param("ownerId") String ownerId);

    /**
     * 使用 PostgreSQL FOR UPDATE SKIP LOCKED 抢占指定 owner 的下一条可执行任务。
     */
    @Select("""
            SELECT j.*
            FROM knowledge_jobs j
            WHERE j.owner_id = #{ownerId}
              AND (
                  (j.status IN ('queued', 'retry') AND j.next_attempt_at <= clock_timestamp())
                  OR (j.status = 'processing' AND j.lease_expires_at <= clock_timestamp())
              )
              AND NOT (
                  j.kind IN ('ingest', 'reindex')
                  AND EXISTS (
                      SELECT 1
                      FROM knowledge_jobs c
                      WHERE c.kind = 'index_cleanup'
                        AND c.target_id = 'ver:' || j.target_id
                        AND c.status IN ('queued', 'retry', 'processing')
                  )
              )
            ORDER BY j.next_attempt_at ASC, j.created_at ASC
            FOR UPDATE OF j SKIP LOCKED
            LIMIT 1
            """)
    KnowledgeJobEntity claimNextJobForOwner(@Param("ownerId") String ownerId);

    /**
     * 检查指定版本是否存在未完成的向量清理任务（用于与重试写入互斥）。
     */
    @Select("""
            SELECT EXISTS (
                SELECT 1
                FROM knowledge_jobs
                WHERE kind = 'index_cleanup'
                  AND target_id = 'ver:' || #{versionId}
                  AND status IN ('queued', 'retry', 'processing')
            )
            """)
    boolean hasActiveVersionCleanup(@Param("versionId") String versionId);

    /**
     * 加行锁读取任务（用于心跳续期、发布与失败状态回写）。
     */
    @Select("SELECT * FROM knowledge_jobs WHERE id = #{id} FOR UPDATE")
    KnowledgeJobEntity lockById(@Param("id") String id);

    /**
     * 基于 execution_epoch 原子续租，防止失租 Worker 覆盖新持有者租约。
     */
    @Update("""
            UPDATE knowledge_jobs
            SET lease_expires_at = clock_timestamp() + (#{leaseSeconds} * INTERVAL '1 second'),
                updated_at = clock_timestamp()
            WHERE id = #{jobId}
              AND status = 'processing'
              AND execution_epoch = #{executionEpoch}
              AND lease_expires_at > clock_timestamp()
            """)
    int renewLease(
            @Param("jobId") String jobId,
            @Param("executionEpoch") int executionEpoch,
            @Param("leaseSeconds") int leaseSeconds);

    /**
     * 显式将任务置为 done 并清空 lease_expires_at 与 error_code。
     */
    @Update("""
            UPDATE knowledge_jobs
            SET status = 'done',
                lease_expires_at = NULL,
                error_code = NULL,
                updated_at = #{updatedAt}
            WHERE id = #{id}
            """)
    int markDone(@Param("id") String id, @Param("updatedAt") Instant updatedAt);

    /**
     * 显式将任务置为 retry 并清空 lease_expires_at。
     */
    @Update("""
            UPDATE knowledge_jobs
            SET status = 'retry',
                lease_expires_at = NULL,
                next_attempt_at = #{nextAttemptAt},
                error_code = #{errorCode},
                updated_at = #{updatedAt}
            WHERE id = #{id}
            """)
    int markRetry(
            @Param("id") String id,
            @Param("nextAttemptAt") Instant nextAttemptAt,
            @Param("errorCode") String errorCode,
            @Param("updatedAt") Instant updatedAt);

    /**
     * 显式将任务置为 failed 并清空 lease_expires_at。
     */
    @Update("""
            UPDATE knowledge_jobs
            SET status = 'failed',
                lease_expires_at = NULL,
                error_code = #{errorCode},
                updated_at = #{updatedAt}
            WHERE id = #{id}
            """)
    int markFailed(
            @Param("id") String id,
            @Param("errorCode") String errorCode,
            @Param("updatedAt") Instant updatedAt);

    /**
     * 显式重新入队任务（如标题变更触发重索引）并清空 lease_expires_at。
     */
    @Update("""
            UPDATE knowledge_jobs
            SET status = 'queued',
                attempt_count = #{attemptCount},
                lease_expires_at = NULL,
                next_attempt_at = #{nextAttemptAt},
                error_code = #{errorCode},
                updated_at = #{updatedAt}
            WHERE id = #{id}
            """)
    int requeueJob(
            @Param("id") String id,
            @Param("attemptCount") int attemptCount,
            @Param("nextAttemptAt") Instant nextAttemptAt,
            @Param("errorCode") String errorCode,
            @Param("updatedAt") Instant updatedAt);
}
