package com.athena.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 全局 Jackson 序列化配置：snake_case 命名策略与 ISO-8601 时间格式。
 */
@Configuration
public class JacksonConfig {

    /**
     * 共享无状态通用 JSON ObjectMapper（已完成模块注册与时间戳禁用，线程安全）。
     */
    private static final ObjectMapper SHARED_JSON_MAPPER = createJsonbMapper();

    /**
     * 共享无状态 SNAKE_CASE ObjectMapper（用于与 OpenAI 等外部蛇形命名协议交互，线程安全）。
     */
    private static final ObjectMapper SHARED_SNAKE_CASE_MAPPER = createSnakeCaseMapper();

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer athenaJacksonCustomizer() {
        return builder -> builder
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /**
     * 提供专用于数据库 JSONB 列的 ObjectMapper（不强制更改动态 Map 键名，仅关闭时间戳数字序列化）。
     */
    public static ObjectMapper createJsonbMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return mapper;
    }

    /**
     * 获取全局复用的通用 JSON ObjectMapper 单例，避免各处重复实例化。
     */
    public static ObjectMapper sharedJsonMapper() {
        return SHARED_JSON_MAPPER;
    }

    /**
     * 获取全局复用的 SNAKE_CASE ObjectMapper 单例。
     */
    public static ObjectMapper sharedSnakeCaseMapper() {
        return SHARED_SNAKE_CASE_MAPPER;
    }

    private static ObjectMapper createSnakeCaseMapper() {
        ObjectMapper mapper = createJsonbMapper();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        return mapper;
    }
}
