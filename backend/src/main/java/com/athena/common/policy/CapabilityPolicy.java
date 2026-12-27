package com.athena.common.policy;

public record CapabilityPolicy(
        ExecutionBudget budget,
        ToolPolicy toolPolicy,
        ModelPolicy modelPolicy,
        DataBoundary dataBoundary) {

    private static final CapabilityPolicy DEFAULT = new CapabilityPolicy(
            ExecutionBudget.defaults(),
            ToolPolicy.unrestricted(),
            ModelPolicy.unrestricted(),
            DataBoundary.unrestricted());

    public CapabilityPolicy {
        budget = budget == null ? ExecutionBudget.defaults() : budget;
        toolPolicy = toolPolicy == null ? ToolPolicy.unrestricted() : toolPolicy;
        modelPolicy = modelPolicy == null ? ModelPolicy.unrestricted() : modelPolicy;
        dataBoundary = dataBoundary == null ? DataBoundary.unrestricted() : dataBoundary;
    }

    public static CapabilityPolicy defaults() {
        return DEFAULT;
    }

    public CapabilityPolicy intersect(CapabilityPolicy other) {
        if (other == null) {
            return this;
        }
        return new CapabilityPolicy(
                this.budget.intersect(other.budget),
                this.toolPolicy.intersect(other.toolPolicy),
                this.modelPolicy.intersect(other.modelPolicy),
                this.dataBoundary.intersect(other.dataBoundary));
    }

    public CapabilityPolicy withBudget(ExecutionBudget budget) {
        return new CapabilityPolicy(budget, toolPolicy, modelPolicy, dataBoundary);
    }

    public CapabilityPolicy withToolPolicy(ToolPolicy toolPolicy) {
        return new CapabilityPolicy(budget, toolPolicy, modelPolicy, dataBoundary);
    }

    public CapabilityPolicy withModelPolicy(ModelPolicy modelPolicy) {
        return new CapabilityPolicy(budget, toolPolicy, modelPolicy, dataBoundary);
    }

    public CapabilityPolicy withDataBoundary(DataBoundary dataBoundary) {
        return new CapabilityPolicy(budget, toolPolicy, modelPolicy, dataBoundary);
    }
}
