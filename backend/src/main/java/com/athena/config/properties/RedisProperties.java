package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "athena.redis")
public record RedisProperties(String url) {

    public static RedisProperties defaults() {
        return new RedisProperties(null);
    }
}
