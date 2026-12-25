package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.model.BlobKey;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface CheckpointBlobMapper extends BaseMapper<CheckpointBlobEntity> {

        @Select("SELECT nextval('seq_checkpoint_blob_version')")
        long nextBlobVersion();

        @Select("<script>"
                        + "SELECT * FROM checkpoint_blobs "
                        + "WHERE thread_id = #{threadId} AND checkpoint_ns = #{checkpointNs} "
                        + "AND (channel_name, version) IN "
                        + "<foreach collection='keys' item='k' open='(' separator=',' close=')'>"
                        + "(#{k.channelName}, #{k.version})"
                        + "</foreach>"
                        + "</script>")
        List<CheckpointBlobEntity> selectByKeys(
                        @Param("threadId") String threadId,
                        @Param("checkpointNs") String checkpointNs,
                        @Param("keys") Collection<BlobKey> keys);
}
