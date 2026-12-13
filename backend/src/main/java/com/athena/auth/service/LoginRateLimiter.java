package com.athena.auth.service;

import com.athena.config.AthenaProperties;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 登录与改密固定窗口限流器：优先使用 Redis Lua 原子脚本，非生产无 Redis 时自动降级内存窗口。
 */
@Component
public class LoginRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(LoginRateLimiter.class);
    private static final String KEY_PREFIX = "athena:rl:";

    // 原子固定窗口脚本：防止 INCR 与 PEXPIRE 分离导致键永不过期，并在超限时拒绝继续递增。
    private static final DefaultRedisScript<Long> CONSUME_SCRIPT = new DefaultRedisScript<>(
            "local limit = tonumber(ARGV[2]) "
                    + "local current = tonumber(redis.call('GET', KEYS[1]) or '0') "
                    + "if current >= limit then "
                    + "  if redis.call('PTTL', KEYS[1]) < 0 then "
                    + "    redis.call('PEXPIRE', KEYS[1], ARGV[1]) "
                    + "  end "
                    + "  return 0 "
                    + "end "
                    + "current = redis.call('INCR', KEYS[1]) "
                    + "if current == 1 or redis.call('PTTL', KEYS[1]) < 0 then "
                    + "  redis.call('PEXPIRE', KEYS[1], ARGV[1]) "
                    + "end "
                    + "return 1",
            Long.class);

    private static final class MemoryWindow {
        long startedAtMillis;
        int count;

        MemoryWindow(long startedAtMillis, int count) {
            this.startedAtMillis = startedAtMillis;
            this.count = count;
        }
    }

    private final StringRedisTemplate redisTemplate;
    private final boolean production;
    private final Clock clock;
    private final Map<String, MemoryWindow> memoryWindows = new ConcurrentHashMap<>();

    @Autowired
    public LoginRateLimiter(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            AthenaProperties properties,
            Clock clock) {
        this(redisTemplateProvider.getIfAvailable(), properties.isProduction(), clock);
    }

    public LoginRateLimiter(StringRedisTemplate redisTemplate, boolean production, Clock clock) {
        this.redisTemplate = redisTemplate;
        this.production = production;
        this.clock = clock;
    }

    /**
     * 尝试消费一次限流额度；超限返回 false，生产环境 Redis 不可用时 fail-safe 抛出 503。
     */
    public boolean consume(String key, int limit, Duration window) {
        if (redisTemplate != null) {
            try {
                Long allowed = redisTemplate.execute(
                        CONSUME_SCRIPT,
                        List.of(KEY_PREFIX + key),
                        String.valueOf(Math.max(1L, window.toMillis())),
                        String.valueOf(limit));
                return allowed != null && allowed == 1L;
            } catch (DataAccessException | IllegalStateException e) {
                log.warn("auth_rate_limit_unavailable operation=consume type={}", e.getClass().getSimpleName());
                throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "rate_limit_unavailable");
            }
        }
        if (production) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "rate_limit_unavailable");
        }
        return consumeInMemory(key, limit, window.toMillis());
    }

    /**
     * 重置指定限流键（登录成功或改密成功后调用）。
     */
    public void reset(String key) {
        if (redisTemplate != null) {
            try {
                redisTemplate.delete(KEY_PREFIX + key);
                return;
            } catch (DataAccessException | IllegalStateException e) {
                log.warn("auth_rate_limit_unavailable operation=reset type={}", e.getClass().getSimpleName());
                throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "rate_limit_unavailable");
            }
        }
        memoryWindows.remove(key);
    }

    /**
     * 返回当前是否启用 Redis 限流后端。
     */
    public boolean isRedisBacked() {
        return redisTemplate != null;
    }

    /**
     * 返回当前内存降级限流窗口表中的键数量。
     */
    public int inMemoryWindowCount() {
        return memoryWindows.size();
    }

    private synchronized boolean consumeInMemory(String key, int limit, long windowMillis) {
        long now = clock.millis();
        MemoryWindow existing = memoryWindows.get(key);
        if (existing == null || now >= existing.startedAtMillis + windowMillis) {
            if (memoryWindows.size() >= 1024) {
                memoryWindows.entrySet().removeIf(entry -> now >= entry.getValue().startedAtMillis + windowMillis);
            }
            memoryWindows.put(key, new MemoryWindow(now, 1));
            return true;
        }
        if (existing.count >= limit) {
            return false;
        }
        existing.count += 1;
        return true;
    }
}
