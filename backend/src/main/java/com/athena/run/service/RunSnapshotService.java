package com.athena.run.service;

import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunSnapshotEntity;
import com.athena.run.mapper.RunSnapshotMapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 读写 run_snapshots 垂直拆分表，并负责向 RunEntity 内存中回填只读快照字段。
 */
@Service
public class RunSnapshotService {

    private final RunSnapshotMapper runSnapshotMapper;

    @Autowired
    public RunSnapshotService(RunSnapshotMapper runSnapshotMapper) {
        this.runSnapshotMapper = runSnapshotMapper;
    }

    public void saveSnapshot(RunEntity run) {
        if (runSnapshotMapper == null || run == null || run.getId() == null) {
            return;
        }
        runSnapshotMapper.insert(RunSnapshotEntity.fromRun(run));
    }

    public RunEntity hydrate(RunEntity run) {
        if (runSnapshotMapper == null || run == null || run.getId() == null) {
            return run;
        }
        RunSnapshotEntity snapshot = runSnapshotMapper.selectById(run.getId());
        if (snapshot != null) {
            run.applySnapshot(snapshot);
        }
        return run;
    }

    public List<RunEntity> hydrateAll(List<RunEntity> runs) {
        if (runSnapshotMapper == null || runs == null || runs.isEmpty()) {
            return runs;
        }
        List<String> runIds =
                runs.stream()
                        .filter(Objects::nonNull)
                        .map(RunEntity::getId)
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList();
        if (runIds.isEmpty()) {
            return runs;
        }
        List<RunSnapshotEntity> snapshots =
                runSnapshotMapper.selectList(
                        new QueryWrapper<RunSnapshotEntity>().in("run_id", runIds));
        if (snapshots == null || snapshots.isEmpty()) {
            return runs;
        }
        Map<String, RunSnapshotEntity> byRunId = new HashMap<>(snapshots.size() * 2);
        for (RunSnapshotEntity snapshot : snapshots) {
            if (snapshot != null && snapshot.getRunId() != null) {
                byRunId.put(snapshot.getRunId(), snapshot);
            }
        }
        for (RunEntity run : runs) {
            if (run != null && run.getId() != null) {
                RunSnapshotEntity snapshot = byRunId.get(run.getId());
                if (snapshot != null) {
                    run.applySnapshot(snapshot);
                }
            }
        }
        return runs;
    }
}
