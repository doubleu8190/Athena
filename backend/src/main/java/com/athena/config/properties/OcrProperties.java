package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.ocr")
public record OcrProperties(
        String baseUrl,
        String apiKey,
        @DefaultValue("120.0") double timeoutSeconds,
        @DefaultValue("20") int maxPagesPerBatch,
        @DefaultValue("20") int minTextChars) {

    public OcrProperties {
        maxPagesPerBatch = Math.max(1, maxPagesPerBatch);
        minTextChars = Math.max(0, minTextChars);
    }

    public static OcrProperties defaults() {
        return new OcrProperties(null, null, 120.0, 20, 20);
    }
}
