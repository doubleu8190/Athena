package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "athena.workers")
public record WorkersProperties(
        RunWorkerProperties run,
        KnowledgeWorkerProperties knowledge,
        MaintenanceWorkerProperties maintenance) {

    public WorkersProperties {
        if (run == null) {
            run = RunWorkerProperties.defaults();
        }
        if (knowledge == null) {
            knowledge = KnowledgeWorkerProperties.defaults();
        }
        if (maintenance == null) {
            maintenance = MaintenanceWorkerProperties.defaults();
        }
    }

    public static WorkersProperties defaults() {
        return new WorkersProperties(
                RunWorkerProperties.defaults(),
                KnowledgeWorkerProperties.defaults(),
                MaintenanceWorkerProperties.defaults());
    }
}
