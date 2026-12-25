package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.GraphArtifactEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface GraphArtifactMapper extends BaseMapper<GraphArtifactEntity> {

    @Select("SELECT * FROM graph_artifacts "
            + "WHERE thread_id = #{threadId} AND content_sha256 = #{contentSha256} "
            + "LIMIT 1")
    @ResultMap("mybatis-plus_GraphArtifactEntity")
    GraphArtifactEntity selectByThreadAndSha256(
            @Param("threadId") String threadId,
            @Param("contentSha256") String contentSha256);

    @Select("SELECT * FROM graph_artifacts "
            + "WHERE thread_id = #{threadId} AND id = #{artifactId}")
    @ResultMap("mybatis-plus_GraphArtifactEntity")
    GraphArtifactEntity selectByThreadAndId(
            @Param("threadId") String threadId,
            @Param("artifactId") String artifactId);
}
