package com.athena.message.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.message.entity.ExecutionMessageEntity;

@Mapper
public interface ExecutionMessageMapper extends BaseMapper<ExecutionMessageEntity> {

    /**
     * 先取得会话行锁再申请序列咨询锁，与挂起输入事务的 sessions FOR UPDATE 保持单一锁顺序。
     */
    @Select("SELECT id FROM sessions WHERE id = #{sessionId} FOR KEY SHARE")
    String lockSessionForExecutionSequence(@Param("sessionId") String sessionId);

    /**
     * 按会话维度的事务级咨询锁串行化 execution_messages.sequence 分配，避免多子 Run 并发写入冲突。
     */
    @Select("SELECT 1 FROM pg_advisory_xact_lock(hashtext(#{lockKey}))")
    Integer advisoryLockSessionExecutionSequence(@Param("lockKey") String lockKey);

    /**
     * 查询会话当前 execution_messages 最大序号。
     */
    @Select("SELECT COALESCE(MAX(sequence), 0) FROM execution_messages WHERE session_id = #{sessionId}")
    long selectMaxSequenceBySessionId(@Param("sessionId") String sessionId);
}
