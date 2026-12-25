package com.athena.run.worker;

import com.athena.common.execution.ExecutionControl;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
class RunStopGuard {

    private final RunMapper runMapper;
    private final RunExecutionControlRegistry controlRegistry;

    RunStopGuard(RunMapper runMapper, RunExecutionControlRegistry controlRegistry) {
        this.runMapper = runMapper;
        this.controlRegistry = controlRegistry;
    }

    ExecutionControl resolveControl(RunEntity run) {
        if (run == null || run.getId() == null) {
            return ExecutionControl.NONE;
        }
        return controlRegistry.getOrNone(run.getId());
    }

    boolean isStopped(RunEntity run, @Nullable ExecutionControl control) {
        return (control != null && control.isCancelled()) || runMapper.isRunOrParentCancelled(run);
    }

    @Nullable
    ToolRoundOutcome checkStop(RunEntity run) {
        ExecutionControl control = resolveControl(run);
        if (control.isAbortedWithoutUserCancel()) {
            return ToolRoundOutcome.LEASE_LOST;
        }
        if (control.isUserCancelled() || runMapper.isRunOrParentCancelled(run)) {
            return ToolRoundOutcome.CANCELLED;
        }
        return null;
    }

    ToolRoundOutcome resolveStopOutcome(RunEntity run) {
        return resolveStopOutcome(run, resolveControl(run));
    }

    ToolRoundOutcome resolveStopOutcome(RunEntity run, @Nullable ExecutionControl control) {
        ExecutionStopReason reason = control != null ? control.stopReason() : ExecutionStopReason.NONE;
        if (reason == ExecutionStopReason.USER_CANCELLED) {
            return ToolRoundOutcome.CANCELLED;
        }
        if (reason == ExecutionStopReason.LEASE_LOST || reason == ExecutionStopReason.SHUTDOWN) {
            return ToolRoundOutcome.LEASE_LOST;
        }
        return runMapper.isRunOrParentCancelled(run)
                ? ToolRoundOutcome.CANCELLED
                : ToolRoundOutcome.LEASE_LOST;
    }
}
