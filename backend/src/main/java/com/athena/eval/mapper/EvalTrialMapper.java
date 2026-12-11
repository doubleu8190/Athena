package com.athena.eval.mapper;

import com.athena.eval.entity.EvalTrialEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface EvalTrialMapper extends BaseMapper<EvalTrialEntity> {

    /**
     * 使用 PostgreSQL FOR UPDATE SKIP LOCKED 抢占下一条待执行的 Trial（受 EvalWorkerScheduler 全局并发上限控制）。
     */
    @Select(
            "UPDATE eval_trials SET status = 'running' "
                    + "WHERE id = ("
                    + "    SELECT t.id FROM eval_trials t "
                    + "    JOIN eval_runs r ON r.id = t.eval_run_id "
                    + "    WHERE t.status = 'pending' "
                    + "      AND r.status IN ('queued', 'running') "
                    + "    ORDER BY t.created_at ASC, t.id ASC "
                    + "    FOR UPDATE OF t SKIP LOCKED "
                    + "    LIMIT 1"
                    + ") "
                    + "RETURNING *")
    @ResultMap("mybatis-plus_EvalTrialEntity")
    EvalTrialEntity claimNextPendingTrial();

    /**
     * 取消指定 Run 下所有尚未开始执行的 PENDING Trial。
     */
    @Update(
            "UPDATE eval_trials SET status = 'cancelled', finished_at = NOW() "
                    + "WHERE eval_run_id = #{evalRunId} AND status = 'pending'")
    int cancelPendingTrials(@Param("evalRunId") String evalRunId);
}
