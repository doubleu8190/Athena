package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface CheckpointMapper extends BaseMapper<CheckpointEntity> {

        @Select("SELECT * FROM checkpoints "
                        + "WHERE thread_id = #{threadId} AND checkpoint_ns = #{checkpointNs} "
                        + "AND checkpoint_id = #{checkpointId}")
        @ResultMap("mybatis-plus_CheckpointEntity")
        CheckpointEntity selectByKey(
                        @Param("threadId") String threadId,
                        @Param("checkpointNs") String checkpointNs,
                        @Param("checkpointId") String checkpointId);

        @Select("SELECT * FROM checkpoints "
                        + "WHERE thread_id = #{threadId} AND checkpoint_ns = #{checkpointNs} "
                        + "ORDER BY created_at DESC, superstep DESC, checkpoint_id DESC "
                        + "LIMIT 1")
        @ResultMap("mybatis-plus_CheckpointEntity")
        CheckpointEntity selectLatestByThreadAndNs(
                        @Param("threadId") String threadId,
                        @Param("checkpointNs") String checkpointNs);

        @Select("SELECT * FROM checkpoints "
                        + "WHERE run_id = #{runId} AND checkpoint_ns = #{checkpointNs} "
                        + "ORDER BY superstep DESC, created_at DESC, checkpoint_id DESC "
                        + "LIMIT 1")
        @ResultMap("mybatis-plus_CheckpointEntity")
        CheckpointEntity selectLatestByRunAndNs(
                        @Param("runId") String runId,
                        @Param("checkpointNs") String checkpointNs);

        @Select("SELECT * FROM checkpoints "
                        + "WHERE thread_id = #{threadId} AND checkpoint_ns = #{checkpointNs} "
                        + "ORDER BY superstep ASC, created_at ASC, checkpoint_id ASC")
        @ResultMap("mybatis-plus_CheckpointEntity")
        List<CheckpointEntity> listByThreadAndNs(
                        @Param("threadId") String threadId,
                        @Param("checkpointNs") String checkpointNs);

        @Select("SELECT * FROM checkpoints "
                        + "WHERE thread_id = #{threadId} AND checkpoint_ns LIKE #{prefixPattern} "
                        + "ORDER BY checkpoint_ns ASC, superstep ASC, created_at ASC")
        @ResultMap("mybatis-plus_CheckpointEntity")
        List<CheckpointEntity> listByNamespacePrefix(
                        @Param("threadId") String threadId,
                        @Param("prefixPattern") String prefixPattern);

        @Select("SELECT * FROM checkpoints "
                        + "WHERE run_id = #{runId} "
                        + "ORDER BY checkpoint_ns ASC, superstep ASC, created_at ASC, checkpoint_id ASC")
        @ResultMap("mybatis-plus_CheckpointEntity")
        List<CheckpointEntity> listByRunId(@Param("runId") String runId);

        @Select("SELECT * FROM checkpoints "
                        + "WHERE thread_id = #{threadId} "
                        + "ORDER BY checkpoint_ns ASC, superstep ASC, created_at ASC, checkpoint_id ASC")
        @ResultMap("mybatis-plus_CheckpointEntity")
        List<CheckpointEntity> listAllByThreadId(@Param("threadId") String threadId);

        @Select("SELECT * FROM checkpoints "
                        + "WHERE checkpoint_id = #{checkpointId} AND checkpoint_ns = #{checkpointNs} "
                        + "ORDER BY created_at DESC LIMIT 1")
        @ResultMap("mybatis-plus_CheckpointEntity")
        CheckpointEntity selectByCheckpointIdAndNs(
                        @Param("checkpointId") String checkpointId,
                        @Param("checkpointNs") String checkpointNs);
}
