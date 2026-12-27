package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ThreadBranchMapper extends BaseMapper<ThreadBranchEntity> {

        @Update("UPDATE thread_branches SET head_checkpoint_id = #{checkpointId}, updated_at = clock_timestamp() "
                        + "WHERE id = #{branchId} AND thread_id = #{threadId}")
        int updateHeadCheckpoint(
                        @Param("threadId") String threadId,
                        @Param("branchId") String branchId,
                        @Param("checkpointId") String checkpointId);

        @Select("SELECT * FROM thread_branches WHERE id = #{branchId} AND thread_id = #{threadId}")
        @ResultMap("mybatis-plus_ThreadBranchEntity")
        ThreadBranchEntity selectByIdAndThread(
                        @Param("branchId") String branchId,
                        @Param("threadId") String threadId);

        @Select("SELECT * FROM thread_branches WHERE id = #{branchId} AND thread_id = #{threadId} FOR UPDATE")
        @ResultMap("mybatis-plus_ThreadBranchEntity")
        ThreadBranchEntity selectByIdAndThreadForUpdate(
                        @Param("branchId") String branchId,
                        @Param("threadId") String threadId);

        @Select("SELECT * FROM thread_branches WHERE id = #{branchId} FOR UPDATE")
        @ResultMap("mybatis-plus_ThreadBranchEntity")
        ThreadBranchEntity selectByIdForUpdate(@Param("branchId") String branchId);

        @Update("UPDATE thread_branches SET graph_version_id = #{graphVersionId}, updated_at = clock_timestamp() "
                        + "WHERE id = #{branchId} AND thread_id = #{threadId}")
        int updateGraphVersion(
                        @Param("threadId") String threadId,
                        @Param("branchId") String branchId,
                        @Param("graphVersionId") String graphVersionId);

        @Select("SELECT * FROM thread_branches WHERE thread_id = #{threadId} ORDER BY created_at ASC, id ASC")
        @ResultMap("mybatis-plus_ThreadBranchEntity")
        List<ThreadBranchEntity> listByThreadId(@Param("threadId") String threadId);

        @Select("SELECT * FROM thread_branches "
                        + "WHERE thread_id = #{threadId} AND base_checkpoint_id = #{baseCheckpointId} "
                        + "AND status = 'ACTIVE' "
                        + "ORDER BY created_at ASC, id ASC")
        @ResultMap("mybatis-plus_ThreadBranchEntity")
        List<ThreadBranchEntity> listSiblingsByBaseCheckpoint(
                        @Param("threadId") String threadId,
                        @Param("baseCheckpointId") String baseCheckpointId);

        @Update("UPDATE thread_branches SET status = 'ARCHIVED', updated_at = clock_timestamp() "
                        + "WHERE id = #{branchId} AND thread_id = #{threadId} AND status = 'ACTIVE'")
        int archiveBranch(@Param("threadId") String threadId, @Param("branchId") String branchId);
}
