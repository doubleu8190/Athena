package com.athena.config.properties;

public class WorkersProperties {
    private RunWorkerProperties run = new RunWorkerProperties();
    private KnowledgeWorkerProperties knowledge = new KnowledgeWorkerProperties();
    private MaintenanceWorkerProperties maintenance = new MaintenanceWorkerProperties();

    public RunWorkerProperties getRun() {
        return run;
    }

    public void setRun(RunWorkerProperties run) {
        this.run = run;
    }

    public KnowledgeWorkerProperties getKnowledge() {
        return knowledge;
    }

    public void setKnowledge(KnowledgeWorkerProperties knowledge) {
        this.knowledge = knowledge;
    }

    public MaintenanceWorkerProperties getMaintenance() {
        return maintenance;
    }

    public void setMaintenance(MaintenanceWorkerProperties maintenance) {
        this.maintenance = maintenance != null ? maintenance : new MaintenanceWorkerProperties();
    }
}
