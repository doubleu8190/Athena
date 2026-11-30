package com.athena.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 全局时间源配置，统一为服务层与基础设施组件提供 UTC 时钟。
 */
@Configuration
public class TimeConfig {

    /**
     * 注册全局 UTC 时钟 Bean（生产环境统一使用 UTC 时间源，单元测试可直接传入 {@code Clock.fixed(...)}）。
     */
    @Bean
    public Clock systemUtcClock() {
        return Clock.systemUTC();
    }
}
