package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.feishu")
public record FeishuProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("https://open.feishu.cn") String baseUrl,
        @DefaultValue("50") int pageSize,
        String appId,
        String appSecret,
        String redirectUri) {

    public FeishuProperties {
        if (baseUrl == null) {
            baseUrl = "https://open.feishu.cn";
        }
    }

    public static FeishuProperties defaults() {
        return new FeishuProperties(false, "https://open.feishu.cn", 50, null, null, null);
    }
}
