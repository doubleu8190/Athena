package com.athena.auth.service;

import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * OAuth 一次性防重放 state 存储（Redis 原子 GET+DEL Lua 脚本 + 非生产内存兜底）。
 */
@Component
public class OAuthStateStore {

    private static final Logger log = LoggerFactory.getLogger(OAuthStateStore.class);
    private static final String KEY_PREFIX = "athena:oauth:state:";
    private static final int MAX_RETURN_TO_LENGTH = 1024;
    private static final int MAX_STATE_LENGTH = 256;
    private static final int MAX_IN_MEMORY_STATES = 2048;

    // 原子读取并删除 state，确保每个 state 至多消费一次且兼容各版本 Redis
    private static final DefaultRedisScript<String> GET_AND_DEL_SCRIPT = new DefaultRedisScript<>(
            "local val = redis.call('GET', KEYS[1]) "
                    + "if val then redis.call('DEL', KEYS[1]) end "
                    + "return val",
            String.class);

    public record StatePayload(String provider, String returnTo) {
    }

    private record MemoryEntry(StatePayload payload, long expiresAtMillis) {
    }

    private final StringRedisTemplate redisTemplate;
    private final boolean production;
    private final Duration stateTtl;
    private final Clock clock;
    private final ObjectMapper objectMapper = JacksonConfig.sharedJsonMapper();
    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, MemoryEntry> memoryEntries = new LinkedHashMap<>();

    @Autowired
    public OAuthStateStore(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            AthenaProperties properties,
            Clock clock) {
        this(
                redisTemplateProvider.getIfAvailable(),
                properties.isProduction(),
                Duration.ofSeconds(properties.getOauthStateTtlSeconds()),
                clock);
    }

    public OAuthStateStore(
            StringRedisTemplate redisTemplate,
            boolean production,
            Duration stateTtl,
            Clock clock) {
        if (stateTtl == null || stateTtl.isZero() || stateTtl.isNegative()) {
            throw new IllegalArgumentException("oauth_state_ttl_must_be_positive");
        }
        this.redisTemplate = redisTemplate;
        this.production = production;
        this.stateTtl = stateTtl;
        this.clock = clock;
    }

    /**
     * 返回当前是否启用 Redis 后端。
     */
    public boolean isRedisBacked() {
        return redisTemplate != null;
    }

    /**
     * 返回配置的 OAuth state 有效期。
     */
    public Duration getStateTtl() {
        return stateTtl;
    }

    /**
     * 返回当前内存降级表中的 state 条目数。
     */
    public synchronized int inMemoryStateCount() {
        return memoryEntries.size();
    }

    /**
     * 校验站内回跳路径，仅允许单斜杠开头的站内相对路径，防止开放重定向与头注入。
     */
    public static String validateSafeReturnTo(String returnTo) {
        if (returnTo == null || returnTo.isEmpty()) {
            return "/";
        }
        if (returnTo.length() > MAX_RETURN_TO_LENGTH) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "invalid_return_to");
        }
        for (int i = 0; i < returnTo.length(); i++) {
            char ch = returnTo.charAt(i);
            if (ch < 32 || ch == 127 || ch == '\\') {
                throw new DomainException(HttpStatus.BAD_REQUEST, "invalid_return_to");
            }
        }
        if (!returnTo.startsWith("/") || returnTo.startsWith("//")) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "invalid_return_to");
        }
        try {
            URI parsed = URI.create(returnTo);
            if (parsed.getScheme() != null || parsed.getAuthority() != null) {
                throw new DomainException(HttpStatus.BAD_REQUEST, "invalid_return_to");
            }
        } catch (IllegalArgumentException e) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "invalid_return_to");
        }
        return returnTo;
    }

    /**
     * 签发高熵随机 state 并写入存储。
     */
    public String issue(String provider, String returnTo) {
        String safeReturnTo = validateSafeReturnTo(returnTo);
        String state = generateToken();
        StatePayload payload = new StatePayload(provider, safeReturnTo);

        if (redisTemplate != null) {
            try {
                String json = objectMapper.writeValueAsString(payload);
                redisTemplate.opsForValue().set(KEY_PREFIX + state, json, stateTtl);
                return state;
            } catch (JsonProcessingException | DataAccessException | IllegalStateException e) {
                log.warn("oauth_state_unavailable operation=issue type={}", e.getClass().getSimpleName());
                throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "oauth_state_unavailable");
            }
        }
        if (production) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "oauth_state_unavailable");
        }
        issueInMemory(state, payload);
        return state;
    }

    /**
     * 原子一次性消费 state；不存在、过期或 provider 不匹配返回 null。
     */
    public StatePayload consume(String state, String provider) {
        if (!isValidStateToken(state)) {
            return null;
        }
        if (redisTemplate != null) {
            String raw;
            try {
                raw = redisTemplate.execute(GET_AND_DEL_SCRIPT, List.of(KEY_PREFIX + state));
            } catch (DataAccessException | IllegalStateException e) {
                log.warn("oauth_state_unavailable operation=consume type={}", e.getClass().getSimpleName());
                throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "oauth_state_unavailable");
            }
            if (raw == null || raw.isBlank()) {
                return null;
            }
            try {
                StatePayload payload = objectMapper.readValue(raw, StatePayload.class);
                if (payload == null || !provider.equals(payload.provider())) {
                    return null;
                }
                return payload;
            } catch (JsonProcessingException e) {
                return null;
            }
        }
        if (production) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "oauth_state_unavailable");
        }
        return consumeInMemory(state, provider);
    }

    private synchronized void issueInMemory(String state, StatePayload payload) {
        long now = clock.millis();
        purgeExpired(now);
        if (memoryEntries.size() >= MAX_IN_MEMORY_STATES) {
            Iterator<String> it = memoryEntries.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        memoryEntries.put(state, new MemoryEntry(payload, now + stateTtl.toMillis()));
    }

    private synchronized StatePayload consumeInMemory(String state, String provider) {
        long now = clock.millis();
        MemoryEntry entry = memoryEntries.remove(state);
        if (entry == null || now >= entry.expiresAtMillis() || !provider.equals(entry.payload().provider())) {
            return null;
        }
        return entry.payload();
    }

    private void purgeExpired(long now) {
        memoryEntries.entrySet().removeIf(entry -> now >= entry.getValue().expiresAtMillis());
    }

    private String generateToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean isValidStateToken(String state) {
        if (state == null || state.isEmpty() || state.length() > MAX_STATE_LENGTH) {
            return false;
        }
        for (int i = 0; i < state.length(); i++) {
            char ch = state.charAt(i);
            if (ch <= 32 || ch == 127) {
                return false;
            }
        }
        return true;
    }
}
