package com.athena.run.mapper;

import com.athena.config.typehandler.JsonNodeTypeHandler;
import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.athena.run.entity.SessionContextLedgerEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SessionContextLedgerMapper extends BaseMapper<SessionContextLedgerEntity> {

    @Results(
            value = {
                @Result(column = "id", property = "id", id = true),
                @Result(column = "session_id", property = "sessionId"),
                @Result(column = "owner_id", property = "ownerId"),
                @Result(column = "covered_through_sequence", property = "coveredThroughSequence"),
                @Result(column = "parent_ledger_id", property = "parentLedgerId"),
                @Result(
                        column = "ledger_json",
                        property = "ledgerJson",
                        typeHandler = JsonNodeTypeHandler.class),
                @Result(
                        column = "active_episode_ids",
                        property = "activeEpisodeIds",
                        typeHandler = StringListJsonbTypeHandler.class),
                @Result(column = "token_count", property = "tokenCount"),
                @Result(column = "run_id", property = "runId"),
                @Result(column = "idempotency_key", property = "idempotencyKey"),
                @Result(column = "policy_version_id", property = "policyVersionId"),
                @Result(column = "created_at", property = "createdAt")
            })
    @Select("SELECT * FROM session_context_ledgers "
            + "WHERE session_id = #{sessionId} "
            + "ORDER BY covered_through_sequence DESC, created_at DESC LIMIT 1")
    SessionContextLedgerEntity selectLatestBySessionId(@Param("sessionId") String sessionId);
}
