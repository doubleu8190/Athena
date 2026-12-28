package com.athena.graph.api;

import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.timetravel.ThreadRunCommandService;
import com.athena.graph.timetravel.ThreadRunCommandService.CreateThreadRunCommand;
import com.athena.graph.timetravel.ThreadRunCommandService.CreatedThreadRun;
import com.athena.graph.timetravel.ThreadRunCommandService.UpgradeBranchGraphVersionCommand;
import com.athena.graph.timetravel.ThreadRunCommandService.UpgradeBranchGraphVersionResult;
import com.athena.graph.timetravel.TimeTravelModels.ActivateBranchResponse;
import com.athena.graph.timetravel.TimeTravelModels.ForkRequest;
import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import com.athena.graph.timetravel.TimeTravelService;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * {@link WorkflowCommandFacade} 的默认实现，委托时间旅行与线程运行命令服务完成写操作。
 */
@Service
public class DefaultWorkflowCommandFacade implements WorkflowCommandFacade {

    private final TimeTravelService timeTravelService;
    private final ThreadRunCommandService threadRunCommandService;
    private final GraphRunMapper graphRunMapper;

    @Autowired
    public DefaultWorkflowCommandFacade(
            TimeTravelService timeTravelService,
            ThreadRunCommandService threadRunCommandService,
            GraphRunMapper graphRunMapper) {
        this.timeTravelService = timeTravelService;
        this.threadRunCommandService = threadRunCommandService;
        this.graphRunMapper = graphRunMapper;
    }

    @Override
    public ForkResult forkAndResume(WorkflowActor actor, ForkRequest request) {
        return timeTravelService.forkAndResume(actor.actorId(), actor.superAdmin(), request);
    }

    @Override
    public ActivateBranchResponse activateBranch(BranchLocator branch, WorkflowActor actor) {
        return timeTravelService.activateBranch(
                branch.threadId(), branch.branchId(), actor.actorId(), actor.superAdmin());
    }

    @Override
    public CreatedThreadRun createQueuedUserRun(CreateThreadRunCommand command) {
        return threadRunCommandService.createQueuedUserRun(command);
    }

    @Override
    public UpgradeBranchGraphVersionResult upgradeBranchGraphVersion(
            UpgradeBranchGraphVersionCommand command) {
        return threadRunCommandService.upgradeBranchGraphVersion(command);
    }

    @Override
    public Optional<GraphRunEntity> claimRunById(
            String runId, String workerId, int leaseSeconds, int executionSeconds) {
        if (runId == null || runId.isBlank() || graphRunMapper == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(
                graphRunMapper.claimRunById(runId, workerId, leaseSeconds, executionSeconds));
    }

    @Override
    public int terminateUnfinishedByEvalTrialId(String evalTrialId, String errorCode) {
        if (evalTrialId == null || evalTrialId.isBlank() || graphRunMapper == null) {
            return 0;
        }
        return graphRunMapper.terminateUnfinishedByEvalTrialId(evalTrialId, errorCode);
    }
}
