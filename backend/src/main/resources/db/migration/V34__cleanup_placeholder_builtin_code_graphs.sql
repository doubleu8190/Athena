-- 清理已迁移为声明式模板的历史占位 CODE 图定义（builtin_*）。
-- 若历史版本已被 threads/thread_branches/graph_runs/checkpoints/eval_* 引用，则保留并标记为 ARCHIVED，避免外键违例。
DO $$
DECLARE
    v_placeholder_slugs CONSTANT TEXT[] := ARRAY[
        'builtin_supervisor_map_reduce',
        'builtin_swarm_handoff',
        'builtin_plan_and_execute',
        'builtin_actor_critic'
    ];
    v_def RECORD;
BEGIN
    FOR v_def IN
        SELECT id
        FROM graph_definitions
        WHERE slug = ANY(v_placeholder_slugs)
          AND kind = 'CODE'
    LOOP
        UPDATE graph_definitions
        SET active_version_id = NULL,
            updated_at = NOW()
        WHERE id = v_def.id;

        DELETE FROM graph_versions gv
        WHERE gv.graph_id = v_def.id
          AND NOT EXISTS (SELECT 1 FROM threads t WHERE t.default_graph_version_id = gv.id)
          AND NOT EXISTS (SELECT 1 FROM thread_branches tb WHERE tb.graph_version_id = gv.id)
          AND NOT EXISTS (SELECT 1 FROM graph_runs gr WHERE gr.graph_version_id = gv.id)
          AND NOT EXISTS (SELECT 1 FROM checkpoints c WHERE c.graph_version_id = gv.id)
          AND NOT EXISTS (SELECT 1 FROM eval_checkpoint_snapshots ecs WHERE ecs.source_graph_version_id = gv.id)
          AND NOT EXISTS (SELECT 1 FROM eval_experiment_variants eev WHERE eev.override_graph_version_id = gv.id)
          AND NOT EXISTS (SELECT 1 FROM eval_trials et WHERE et.graph_version_id = gv.id);

        UPDATE graph_versions
        SET status = 'ARCHIVED',
            updated_at = NOW()
        WHERE graph_id = v_def.id
          AND status <> 'ARCHIVED';

        IF NOT EXISTS (SELECT 1 FROM graph_versions WHERE graph_id = v_def.id) THEN
            DELETE FROM graph_definitions WHERE id = v_def.id;
        END IF;
    END LOOP;
END $$;
