package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.workers.run")
public record RunWorkerProperties(@DefaultValue("30") int subagentDefaultMaxLlmRequests) {

    public RunWorkerProperties {
        subagentDefaultMaxLlmRequests = Math.max(1, subagentDefaultMaxLlmRequests);
    }

    public static RunWorkerProperties defaults() {
        return new RunWorkerProperties(8);
    }
}
