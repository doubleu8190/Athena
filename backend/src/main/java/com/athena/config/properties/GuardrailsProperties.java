package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.guardrails")
public record GuardrailsProperties(@DefaultValue("true") boolean enabled) {

    public static GuardrailsProperties defaults() {
        return new GuardrailsProperties(true);
    }
}
