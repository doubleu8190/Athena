package com.athena.org.client;

import com.athena.config.properties.FeishuProperties;
import java.time.Clock;
import org.springframework.web.client.RestClient;

/**
 * 供 org 集成测试通过 Spring MockRestServiceServer 装配真实 FeishuClient 的工厂类。
 */
public final class FeishuClientTestFactory {

    private FeishuClientTestFactory() {}

    public static FeishuClient create(
            FeishuProperties config, RestClient restClient, String baseUrl, Clock clock) {
        return new FeishuClient(config, restClient, baseUrl, clock);
    }
}
