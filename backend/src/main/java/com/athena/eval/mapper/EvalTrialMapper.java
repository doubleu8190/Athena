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
     * 使用 PostgreSQL FOR UPDATE SKIP LOCKED 抢占下一条待执行的在线 Trial：
     * 1. 排除 trigger_source = 'cli' 的任务（由 CLI 进程自行消费）；
     * 2. 强制单个 EvalRun 的运行中 Trial 数不超过其 concurrency_limit。
     */
    @Select(
            "UPDATE eval_trials SET status = 'RUNNING' "
                    + "WHERE id = ("
                    + "    SELECT t.id FROM eval_trials t "
                    + "    JOIN eval_runs r ON r.id = t.eval_run_id "
                    + "    WHERE t.status = 'PENDING' "
                    + "      AND r.status IN ('QUEUED', 'RUNNING') "
                    + "      AND r.trigger_source <> 'cli' "
                    + "      AND ("
                    + "          SELECT COUNT(*) FROM eval_trials t2 "
                    + "          WHERE t2.eval_run_id = r.id AND t2.status = 'RUNNING'"
                    + "      ) < r.concurrency_limit "
                    + "    ORDER BY t.created_at ASC, t.id ASC "
                    + "    FOR UPDATE OF r, t SKIP LOCKED "
                    + "    LIMIT 1"
                    + ") "
                    + "RETURNING *")
    @ResultMap("mybatis-plus_EvalTrialEntity")
    EvalTrialEntity claimNextPendingTrial();

    /**
     * 原子抢占指定 EvalRun 下的下一条 PENDING Trial（供 CLI 串行消费）。
     */
    @Select(
            "UPDATE eval_trials SET status = 'RUNNING' "
                    + "WHERE id = ("
                    + "    SELECT id FROM eval_trials "
                    + "    WHERE eval_run_id = #{evalRunId} AND status = 'PENDING' "
                    + "    ORDER BY created_at ASC, id ASC "
                    + "    FOR UPDATE SKIP LOCKED "
                    + "    LIMIT 1"
                    + ") "
                    + "RETURNING *")
    @ResultMap("mybatis-plus_EvalTrialEntity")
    EvalTrialEntity claimNextPendingTrialForRun(@Param("evalRunId") String evalRunId);

    /**
     * 取消指定 Run 下所有尚未开始执行的 PENDING Trial。
     */
    @Update(
            "UPDATE eval_trials SET status = 'CANCELLED', finished_at = NOW() "
                    + "WHERE eval_run_id = #{evalRunId} AND status = 'PENDING'")
    int cancelPendingTrials(@Param("evalRunId") String evalRunId);
}
