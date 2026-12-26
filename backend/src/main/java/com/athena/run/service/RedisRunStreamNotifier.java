package com.athena.run.service;

import com.athena.graph.core.RunStreamNotifier;
import java.util.Map;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
public class RedisRunStreamNotifier implements RunStreamNotifier {

    private final StringRedisTemplate redisTemplate;

    public RedisRunStreamNotifier(@Nullable StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public void publishInterruptEvent(String runId, Map<String, String> fields) {
        if (redisTemplate == null) {
            return;
        }
        redisTemplate.opsForStream().add(RunStreamProtocol.streamKey(runId), fields);
        redisTemplate.convertAndSend(RunStreamProtocol.NOTIFY_CHANNEL, runId);
    }
}
