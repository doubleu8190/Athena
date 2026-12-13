package com.athena.config.properties;

public class SkillProperties {
    private String pythonExecutable;
    private String tempRoot;
    private int executionTimeoutSeconds = 60;
    private double maxZipCompressionRatio = 200.0;

    public String getPythonExecutable() {
        return pythonExecutable;
    }

    public void setPythonExecutable(String pythonExecutable) {
        this.pythonExecutable = pythonExecutable;
    }

    public String getTempRoot() {
        return tempRoot;
    }

    public void setTempRoot(String tempRoot) {
        this.tempRoot = tempRoot;
    }

    public int getExecutionTimeoutSeconds() {
        return executionTimeoutSeconds;
    }

    public void setExecutionTimeoutSeconds(int executionTimeoutSeconds) {
        this.executionTimeoutSeconds = executionTimeoutSeconds;
    }

    public double getMaxZipCompressionRatio() {
        return maxZipCompressionRatio;
    }

    public void setMaxZipCompressionRatio(double maxZipCompressionRatio) {
        this.maxZipCompressionRatio = maxZipCompressionRatio;
    }
}
