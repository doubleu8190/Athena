package com.athena.maintenance.worker;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 图引擎高增长表（checkpoint_writes / run_step_metrics / tool_call_audit）分批归档清理任务。
 */
@Component
public class GraphHistoryRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(GraphHistoryRetentionJob.class);

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final int retentionDays;
    private final int batchLimit;

    @Autowired
    public GraphHistoryRetentionJob(
            JdbcTemplate jdbcTemplate,
            Clock clock,
            @Value("${athena.maintenance.graph-retention-days:90}") int retentionDays,
            @Value("${athena.maintenance.graph-retention-batch-limit:5000}") int batchLimit) {
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.retentionDays = Math.max(7, retentionDays);
        this.batchLimit = Math.max(100, batchLimit);
    }

    @Scheduled(cron = "${athena.maintenance.graph-retention-cron:0 30 3 * * *}")
    public Map<String, Integer> runRetentionPass() {
        Instant cutoff = clock.instant().minus(Duration.ofDays(retentionDays));
        Map<String, Integer> summary = new LinkedHashMap<>();
        summary.put("checkpoint_writes", pruneExpiredCheckpointWrites(cutoff));
        summary.put("run_step_metrics", pruneExpiredRows("run_step_metrics", "id", cutoff));
        summary.put("tool_call_audit", pruneExpiredRows("tool_call_audit", "id", cutoff));
        log.info("graph_history_retention_completed cutoff={} deleted={}", cutoff, summary);
        return summary;
    }

    private int pruneExpiredCheckpointWrites(Instant cutoff) {
        try {
            // 仅清理已过期且不属于活跃分支头节点或中断检查点的增量写入记录。
            String sql = """
                    DELETE FROM checkpoint_writes
                    WHERE ctid IN (
                        SELECT w.ctid
                        FROM checkpoint_writes w
                        JOIN graph_checkpoints c
                          ON c.thread_id = w.thread_id
                         AND c.checkpoint_ns = w.checkpoint_ns
                         AND c.checkpoint_id = w.checkpoint_id
                        WHERE c.created_at < ?
                          AND c.status <> 'INTERRUPTED'
                          AND NOT EXISTS (
                              SELECT 1 FROM thread_branches b
                              WHERE b.thread_id = c.thread_id
                                AND b.head_checkpoint_id = c.checkpoint_id
                          )
                        LIMIT ?
                    )
                    """;
            Integer deleted = jdbcTemplate.update(sql, java.sql.Timestamp.from(cutoff), batchLimit);
            return deleted == null ? 0 : deleted;
        } catch (Exception e) {
            log.warn("graph_retention_checkpoint_writes_skipped err={}", e.getMessage());
            return 0;
        }
    }

    private int pruneExpiredRows(String tableName, String pkColumn, Instant cutoff) {
        try {
            String sql = "DELETE FROM " + tableName + " WHERE " + pkColumn + " IN ("
                    + "SELECT " + pkColumn + " FROM " + tableName
                    + " WHERE created_at < ? ORDER BY created_at ASC LIMIT ?)";
            Integer deleted = jdbcTemplate.update(sql, java.sql.Timestamp.from(cutoff), batchLimit);
            return deleted == null ? 0 : deleted;
        } catch (Exception e) {
            log.warn("graph_retention_table_skipped table={} err={}", tableName, e.getMessage());
            return 0;
        }
    }
}
