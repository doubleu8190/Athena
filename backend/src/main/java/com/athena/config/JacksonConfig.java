package com.athena.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class JacksonConfig {

    private static final ObjectMapper SHARED_JSON_MAPPER = createJsonbMapper();
    private static final ObjectMapper SHARED_SNAKE_CASE_MAPPER = createSnakeCaseMapper();

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer athenaJacksonCustomizer() {
        return builder -> builder
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .featuresToEnable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    // 数据库 JSONB 列不强制更改动态 Map 键名，仅关闭时间戳数字序列化
    public static ObjectMapper createJsonbMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return mapper;
    }

    public static ObjectMapper sharedJsonMapper() {
        return SHARED_JSON_MAPPER;
    }

    public static ObjectMapper sharedSnakeCaseMapper() {
        return SHARED_SNAKE_CASE_MAPPER;
    }

    private static ObjectMapper createSnakeCaseMapper() {
        ObjectMapper mapper = createJsonbMapper();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        return mapper;
    }
}
