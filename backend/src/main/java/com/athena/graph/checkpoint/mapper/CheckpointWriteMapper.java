package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.CheckpointWriteEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface CheckpointWriteMapper extends BaseMapper<CheckpointWriteEntity> {

        @Insert("INSERT INTO checkpoint_writes "
                        + "(thread_id, checkpoint_ns, checkpoint_id, run_id, superstep, task_id, write_idx,"
                        + " write_kind, channel_name, value, task_path, created_at) "
                        + "VALUES (#{threadId}, #{checkpointNs}, #{checkpointId}, #{runId}, #{superstep},"
                        + " #{taskId}, #{writeIdx}, #{writeKind}, #{channelName},"
                        + " #{value,typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler},"
                        + " #{taskPath}, COALESCE(#{createdAt}, clock_timestamp())) "
                        + "ON CONFLICT (thread_id, checkpoint_ns, checkpoint_id, task_id, write_idx) DO NOTHING")
        int insertIgnoreConflict(CheckpointWriteEntity entity);

        @Select("SELECT * FROM checkpoint_writes "
                        + "WHERE thread_id = #{threadId} AND checkpoint_ns = #{checkpointNs} "
                        + "AND checkpoint_id = #{checkpointId} "
                        + "ORDER BY task_id ASC, write_idx ASC")
        @ResultMap("mybatis-plus_CheckpointWriteEntity")
        List<CheckpointWriteEntity> selectByTargetCheckpoint(
                        @Param("threadId") String threadId,
                        @Param("checkpointNs") String checkpointNs,
                        @Param("checkpointId") String checkpointId);

        @Select("SELECT * FROM checkpoint_writes "
                        + "WHERE run_id = #{runId} AND checkpoint_ns = #{checkpointNs} "
                        + "AND superstep = #{superstep} "
                        + "ORDER BY task_id ASC, write_idx ASC")
        @ResultMap("mybatis-plus_CheckpointWriteEntity")
        List<CheckpointWriteEntity> selectByRunNsAndSuperstep(
                        @Param("runId") String runId,
                        @Param("checkpointNs") String checkpointNs,
                        @Param("superstep") int superstep);
}
