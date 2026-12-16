package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.skill")
public record SkillProperties(
        String pythonExecutable,
        String tempRoot,
        @DefaultValue("60") int executionTimeoutSeconds,
        @DefaultValue("200.0") double maxZipCompressionRatio) {

    public static SkillProperties defaults() {
        return new SkillProperties(null, null, 60, 200.0);
    }
}
