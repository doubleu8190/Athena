package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ThreadBranchMapper extends BaseMapper<ThreadBranchEntity> {

        @Update("UPDATE thread_branches SET head_checkpoint_id = #{checkpointId}, updated_at = clock_timestamp() "
                        + "WHERE id = #{branchId} AND thread_id = #{threadId}")
        int updateHeadCheckpoint(
                        @Param("threadId") String threadId,
                        @Param("branchId") String branchId,
                        @Param("checkpointId") String checkpointId);
}
