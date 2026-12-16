package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.storage")
public record StorageProperties(
        String endpoint,
        String accessKey,
        String secretKey,
        String bucket,
        @DefaultValue("true") boolean secure) {

    public static StorageProperties defaults() {
        return new StorageProperties(null, null, null, null, true);
    }
}
