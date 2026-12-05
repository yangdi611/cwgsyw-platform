package com.cwgsyw.platform.module.workflow.runtime;

import com.cwgsyw.platform.module.workflow.event.WorkflowBusinessInstance;
import com.cwgsyw.platform.security.SecurityUser;

import java.util.List;

/**
 * 统一流程运行门面。
 *
 * <p>业务模块（日报、Wiki、变更文档等）只通过本门面与流程引擎交互，
 * 不得直接调用 Flowable 的 RuntimeService/TaskService/RepositoryService。
 */
public interface WorkflowRuntimeFacade {

    /**
     * 启动业务流程。
     *
     * <p>流程：查询绑定 -> 校验流程定义 -> adapter 构造变量 -> 按 processDefinitionId 启动
     * -> 写 workflow_business_instance -> 返回关联记录。业务状态回写由调用方在同一事务内完成。
     */
    WorkflowBusinessInstance startBusinessProcess(WorkflowStartCommand command);

    /**
     * 完成审批任务。
     *
     * <p>校验：任务存在、当前用户是 assignee 或候选人、具备业务审批权限、业务对象可审批、流程未挂起。
     */
    void completeTask(WorkflowTaskCompleteCommand command);

    /** 当前用户的待办任务（含业务摘要）。 */
    List<WorkflowTaskSummary> listMyTasks(SecurityUser user);

    /** 当前用户所在组的待办任务（含业务摘要）。 */
    List<WorkflowTaskSummary> listGroupTasks(SecurityUser user);

    /** 指定业务对象是否存在运行中的统一流程。 */
    boolean hasRunningBusinessProcess(String tenantId, String businessType, String businessId);

    /** 取消业务流程（终止运行中实例并回写 cancelled）。 */
    void cancelBusinessProcess(String tenantId, String businessType, String businessId,
                               Long operatorId, String reason);

    /**
     * 精确清理 remediation 测试业务对象的 runtime/history 和映射。
     * 调用方必须先完成业务对象 runId 归属校验。
     */
    void purgeBusinessProcessForRemediation(String tenantId, String businessType, String businessId);

    /** 流程实例当前未完成的任务 id。 */
    List<String> listActiveTaskIds(String processInstanceId);

    /** 用户是否是任务的处理人或候选人，判定规则与审批时相同（不含业务权限）。 */
    boolean isTaskCandidate(String taskId, SecurityUser user);

    /**
     * 当前用户在该单据上可以处理的运行中任务（本人已认领的优先，其次是候选任务），限本租户。
     * 没有时返回空；不校验业务状态，业务状态由 {@link #completeTask} 经适配器校验。
     */
    java.util.Optional<String> findCandidateTaskId(SecurityUser user, String businessType, String businessId);
}
