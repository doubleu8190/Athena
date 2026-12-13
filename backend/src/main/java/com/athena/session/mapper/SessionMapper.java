package com.athena.session.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.athena.session.entity.SessionEntity;

@Mapper
public interface SessionMapper extends BaseMapper<SessionEntity> {

        /**
         * 锁定指定用户的未删除会话行。
         */
        @Select("SELECT * FROM sessions "
                        + "WHERE id = #{id} AND owner_id = #{ownerId} AND deleted_at IS NULL "
                        + "FOR UPDATE")
        SessionEntity selectActiveByIdAndOwnerForUpdate(
                        @Param("id") String id, @Param("ownerId") String ownerId);

        /**
         * 锁定指定用户的会话行（含已软删除记录，保证删除幂等性）。
         */
        @Select("SELECT * FROM sessions WHERE id = #{id} AND owner_id = #{ownerId} FOR UPDATE")
        SessionEntity selectByIdAndOwnerForUpdate(
                        @Param("id") String id, @Param("ownerId") String ownerId);

        /**
         * 条件更新会话标题：仅当未软删除且 title IS NULL 时写入，绝不覆盖用户手动标题。
         */
        @Update("UPDATE sessions SET title = #{title} "
                        + "WHERE id = #{sessionId} AND owner_id = #{ownerId} "
                        + "AND deleted_at IS NULL AND title IS NULL")
        int setTitleIfEmpty(
                        @Param("ownerId") String ownerId,
                        @Param("sessionId") String sessionId,
                        @Param("title") String title);

        /**
         * 检查会话是否存在尚未结束的活跃 Run。
         */
        @Select("SELECT COUNT(*) FROM runs WHERE session_id = #{sessionId} "
                        + "AND status IN ('queued', 'running', 'waiting_for_input', "
                        + "'waiting_for_approval', 'waiting_for_subagents', 'cancelling')")
        long countActiveRuns(@Param("sessionId") String sessionId);

        /**
         * 检查项目下是否存在未删除的关联会话。
         */
        @Select("SELECT EXISTS(SELECT 1 FROM sessions "
                        + "WHERE owner_id = #{ownerId} AND project_id = #{projectId} "
                        + "AND deleted_at IS NULL)")
        boolean hasActiveSessionForProject(
                        @Param("ownerId") String ownerId, @Param("projectId") String projectId);

        /**
         * 锁定指定项目下的全部未删除会话 ID（按 id 排序防止死锁）。
         */
        @Select("SELECT id FROM sessions "
                        + "WHERE owner_id = #{ownerId} AND project_id = #{projectId} "
                        + "AND deleted_at IS NULL ORDER BY id FOR UPDATE")
        List<String> selectActiveSessionIdsByProjectForUpdate(
                        @Param("ownerId") String ownerId, @Param("projectId") String projectId);

        /**
         * 批量统计给定会话集合中的活跃 Run 数量。
         */
        @Select("<script>"
                        + "SELECT COUNT(*) FROM runs WHERE session_id IN "
                        + "<foreach collection='sessionIds' item='sid' open='(' separator=',' close=')'>"
                        + "#{sid}"
                        + "</foreach>"
                        + " AND status IN ('queued', 'running', 'waiting_for_input', "
                        + "'waiting_for_approval', 'waiting_for_subagents', 'cancelling')"
                        + "</script>")
        long countActiveRunsBySessionIds(@Param("sessionIds") List<String> sessionIds);

        /**
         * 解绑指定项目下的全部未删除会话。
         */
        @Update("UPDATE sessions SET project_id = NULL "
                        + "WHERE owner_id = #{ownerId} AND project_id = #{projectId} "
                        + "AND deleted_at IS NULL")
        int detachProjectSessions(
                        @Param("ownerId") String ownerId, @Param("projectId") String projectId);

        /**
         * 共享锁定指定用户的未删除项目行，供会话创建/归属切换校验存在性并避免与删项目并发冲突。
         */
        @Select("SELECT id FROM projects "
                        + "WHERE id = #{projectId} AND owner_id = #{ownerId} AND deleted_at IS NULL "
                        + "FOR SHARE")
        String selectActiveProjectIdForShare(
                        @Param("projectId") String projectId, @Param("ownerId") String ownerId);
}
