package com.athena.run.mapper;

import com.athena.config.typehandler.JsonNodeTypeHandler;
import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.athena.run.entity.SessionContextEpisodeEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface SessionContextEpisodeMapper extends BaseMapper<SessionContextEpisodeEntity> {

    @Results(
            id = "episodeResultMap",
            value = {
                @Result(column = "id", property = "id", id = true),
                @Result(column = "session_id", property = "sessionId"),
                @Result(column = "owner_id", property = "ownerId"),
                @Result(column = "level", property = "level"),
                @Result(column = "start_seq", property = "startSeq"),
                @Result(column = "end_seq", property = "endSeq"),
                @Result(
                        column = "child_episode_ids",
                        property = "childEpisodeIds",
                        typeHandler = StringListJsonbTypeHandler.class),
                @Result(
                        column = "payload_json",
                        property = "payloadJson",
                        typeHandler = JsonNodeTypeHandler.class),
                @Result(column = "token_count", property = "tokenCount"),
                @Result(column = "verification_status", property = "verificationStatus"),
                @Result(column = "folded_into_episode_id", property = "foldedIntoEpisodeId"),
                @Result(column = "run_id", property = "runId"),
                @Result(column = "created_at", property = "createdAt")
            })
    @Select("<script>"
            + "SELECT * FROM session_context_episodes "
            + "WHERE session_id = #{sessionId} "
            + "  AND id IN "
            + "<foreach collection='ids' item='eid' open='(' separator=',' close=')'>#{eid}</foreach> "
            + "ORDER BY start_seq ASC, end_seq ASC, created_at ASC"
            + "</script>")
    List<SessionContextEpisodeEntity> selectBySessionAndIds(
            @Param("sessionId") String sessionId, @Param("ids") List<String> ids);

    @Update("<script>"
            + "UPDATE session_context_episodes "
            + "SET folded_into_episode_id = #{targetEpisodeId} "
            + "WHERE session_id = #{sessionId} "
            + "  AND id IN "
            + "<foreach collection='sourceEpisodeIds' item='eid' open='(' separator=',' close=')'>#{eid}</foreach>"
            + "</script>")
    int markFoldedInto(
            @Param("sessionId") String sessionId,
            @Param("sourceEpisodeIds") List<String> sourceEpisodeIds,
            @Param("targetEpisodeId") String targetEpisodeId);

    @Results(
            value = {
                @Result(column = "id", property = "id", id = true),
                @Result(column = "session_id", property = "sessionId"),
                @Result(column = "owner_id", property = "ownerId"),
                @Result(column = "level", property = "level"),
                @Result(column = "start_seq", property = "startSeq"),
                @Result(column = "end_seq", property = "endSeq"),
                @Result(
                        column = "child_episode_ids",
                        property = "childEpisodeIds",
                        typeHandler = StringListJsonbTypeHandler.class),
                @Result(
                        column = "payload_json",
                        property = "payloadJson",
                        typeHandler = JsonNodeTypeHandler.class),
                @Result(column = "token_count", property = "tokenCount"),
                @Result(column = "verification_status", property = "verificationStatus"),
                @Result(column = "folded_into_episode_id", property = "foldedIntoEpisodeId"),
                @Result(column = "run_id", property = "runId"),
                @Result(column = "created_at", property = "createdAt")
            })
    @Select("SELECT * FROM session_context_episodes "
            + "WHERE session_id = #{sessionId} "
            + "  AND payload_json::text ILIKE CONCAT('%', #{query}, '%') "
            + "ORDER BY level ASC, start_seq DESC, created_at DESC "
            + "LIMIT #{limit}")
    List<SessionContextEpisodeEntity> searchByPayloadKeyword(
            @Param("sessionId") String sessionId,
            @Param("query") String query,
            @Param("limit") int limit);
}
