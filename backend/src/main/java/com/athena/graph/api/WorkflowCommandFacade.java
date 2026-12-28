package com.athena.graph.api;

import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.timetravel.ThreadRunCommandService.CreateThreadRunCommand;
import com.athena.graph.timetravel.ThreadRunCommandService.CreatedThreadRun;
import com.athena.graph.timetravel.ThreadRunCommandService.UpgradeBranchGraphVersionCommand;
import com.athena.graph.timetravel.ThreadRunCommandService.UpgradeBranchGraphVersionResult;
import com.athena.graph.timetravel.TimeTravelModels.ActivateBranchResponse;
import com.athena.graph.timetravel.TimeTravelModels.ForkRequest;
import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import java.util.Optional;

/**
 * 工作流写操作门面接口，供上层控制器与评测/调度模块以统一契约发起分支分叉、切换、建跑与版本升级。
 */
public interface WorkflowCommandFacade {

    /**
     * 调用方身份值对象。
     *
     * @param actorId    操作人用户标识。
     * @param superAdmin 是否具备超级管理员权限。
     */
    record WorkflowActor(String actorId, boolean superAdmin) {
    }

    /**
     * 线程分支定位坐标。
     *
     * @param threadId 线程标识。
     * @param branchId 分支标识。
     */
    record BranchLocator(String threadId, String branchId) {
    }

    /**
     * 从指定检查点分叉新分支并按请求决定是否立即恢复执行。
     *
     * @param actor   操作人身份。
     * @param request 分叉请求参数。
     * @return 分叉结果。
     */
    ForkResult forkAndResume(WorkflowActor actor, ForkRequest request);

    /**
     * 切换线程当前激活分支。
     *
     * @param branch 线程与分支定位坐标。
     * @param actor  操作人身份。
     * @return 分支激活结果。
     */
    ActivateBranchResponse activateBranch(BranchLocator branch, WorkflowActor actor);

    /**
     * 创建一条排队中的用户消息运行记录。
     *
     * @param command 创建命令。
     * @return 新建运行记录摘要。
     */
    CreatedThreadRun createQueuedUserRun(CreateThreadRunCommand command);

    /**
     * 升级指定分支绑定的声明式图版本。
     *
     * @param command 升级命令。
     * @return 升级结果。
     */
    UpgradeBranchGraphVersionResult upgradeBranchGraphVersion(
            UpgradeBranchGraphVersionCommand command);

    /**
     * 按运行标识尝试抢占执行租约。
     *
     * @param runId            运行标识。
     * @param workerId         执行器标识。
     * @param leaseSeconds     租约时长（秒）。
     * @param executionSeconds 最大执行时长（秒）。
     * @return 抢占成功后的运行实体；未抢占到则返回空。
     */
    Optional<GraphRunEntity> claimRunById(
            String runId, String workerId, int leaseSeconds, int executionSeconds);

    /**
     * 终止指定评测试验下所有未完成的图运行。
     *
     * @param evalTrialId 评测试验标识。
     * @param errorCode   终止错误码。
     * @return 终止的运行记录数量。
     */
    int terminateUnfinishedByEvalTrialId(String evalTrialId, String errorCode);
}
