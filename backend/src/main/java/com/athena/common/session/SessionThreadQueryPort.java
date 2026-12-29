package com.athena.common.session;

import java.time.Instant;
import java.util.Optional;
import org.springframework.lang.Nullable;

/**
 * 会话与图执行线程之间的只读查询及工作流线程初始化端口。
 */
public interface SessionThreadQueryPort {

    /**
     * 根据会话 ID 查询关联的执行线程及工作流摘要。
     *
     * @param sessionId 会话 ID
     * @return 关联线程信息；未创建线程时返回 {@link Optional#empty()}
     */
    Optional<SessionThreadRef> findBySessionId(String sessionId);

    /**
     * 为新创建的会话初始化绑定指定声明式工作流版本的线程与主分支。
     *
     * @param command 初始化命令参数
     * @return 新建的线程与分支引用（含工作流摘要）
     */
    default SessionThreadRef initializeWorkflowThread(InitializeWorkflowThreadCommand command) {
        throw new UnsupportedOperationException("workflow_thread_init_not_supported");
    }

    /**
     * 初始化工作流会话线程的命令参数。
     *
     * @param sessionId 会话 ID
     * @param ownerId 会话所属用户 ID
     * @param graphVersionId 要绑定的已发布声明式图版本 ID
     * @param now 创建时间戳
     */
    record InitializeWorkflowThreadCommand(
            String sessionId, String ownerId, String graphVersionId, Instant now) {}

    /**
     * 会话绑定的声明式工作流摘要引用。
     *
     * @param graphId 工作流定义 ID
     * @param graphVersionId 绑定的图版本 ID
     * @param slug 工作流唯一标识
     * @param name 工作流展示名称
     */
    record SessionWorkflowRef(String graphId, String graphVersionId, String slug, String name) {}

    /**
     * 会话关联的线程与活跃分支引用。
     *
     * @param threadId 线程 ID
     * @param activeBranchId 当前活跃分支 ID
     * @param workflow 绑定的工作流摘要；普通对话会话可为 {@code null}
     */
    record SessionThreadRef(
            String threadId, String activeBranchId, @Nullable SessionWorkflowRef workflow) {

        public SessionThreadRef(String threadId, String activeBranchId) {
            this(threadId, activeBranchId, null);
        }
    }
}
