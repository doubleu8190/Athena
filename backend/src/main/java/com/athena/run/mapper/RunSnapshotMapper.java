package com.athena.run.mapper;

import com.athena.run.entity.RunSnapshotEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * Run 不可变配置快照 Mapper（对应 run_snapshots 表）。
 */
@Mapper
public interface RunSnapshotMapper extends BaseMapper<RunSnapshotEntity> {}
