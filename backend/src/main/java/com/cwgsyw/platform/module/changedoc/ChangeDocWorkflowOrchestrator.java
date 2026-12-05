package com.cwgsyw.platform.module.changedoc;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.cwgsyw.platform.module.changedoc.dto.ChangeDocVO;
import com.cwgsyw.platform.module.notification.NotificationMapper;
import com.cwgsyw.platform.module.notification.entity.NotificationMessage;
import com.cwgsyw.platform.module.workflow.adapter.ChangeDocWorkflowAdapter;
import com.cwgsyw.platform.module.workflow.binding.ProcessBindingService;
import com.cwgsyw.platform.module.workflow.runtime.WorkflowRuntimeFacade;
import com.cwgsyw.platform.module.workflow.runtime.WorkflowStartCommand;
import com.cwgsyw.platform.module.workflow.runtime.WorkflowTaskCompleteCommand;
import com.cwgsyw.platform.common.BusinessException;
import org.springframework.util.StringUtils;
import com.cwgsyw.platform.security.SecurityUser;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ChangeDocWorkflowOrchestrator {

    private final ChangeDocService changeDocService;
    private final ProcessBindingService bindingService;
    private final WorkflowRuntimeFacade workflowRuntimeFacade;
    private final NotificationMapper notificationMapper;
    private final ChangeDocAccessPolicy accessPolicy;

    static final String APPROVE_PERMISSION = "change_doc:approve";

    @Transactional
    public ChangeDocVO submit(SecurityUser user, Long id) {
        ChangeDocVO doc = changeDocService.submit(user, id);
        if ("pending".equals(doc.getStatus())) {
            startIfConfigured(user, id);
        }
        return doc;
    }

    @Transactional
    public ChangeDocVO submitPlan(SecurityUser user, Long id) {
        ChangeDocVO doc = changeDocService.submitPlan(user, id);
        startIfConfigured(user, id);
        return doc;
    }

    /**
     * 审批变更文档。
     * <ul>
     *   <li>已进入统一流程：当前用户必须是该单据运行中任务的处理人或候选人，不要求全局 {@code change_doc:approve}；
     *       单据状态和租户由流程运行时经适配器校验。</li>
     *   <li>未进入流程（旧的直接审批）：仍要求 {@code change_doc:approve} 和编辑规则；锁定单据后再次确认流程未启动。</li>
     * </ul>
     */
    @Transactional
    public ChangeDocVO approve(SecurityUser user, Long id, String comment, boolean approved) {
        if (inWorkflow(user, id)) return approveInWorkflow(user, id, comment, approved);
        if (!hasPermission(user, APPROVE_PERMISSION)) {
            throw BusinessException.forbidden("CHANGE_DOC_APPROVE_DENIED", "缺少变更文档审批权限");
        }
        changeDocService.lockPendingForWorkflowDecision(user, id);
        if (inWorkflow(user, id)) {
            throw new IllegalStateException("该变更文档已进入统一流程，请由当前审批人审批");
        }
        return changeDocService.approve(user, id, comment, approved);
    }

    /** 当前用户能否审批这张单据，用于详情页显示审批按钮；不满足任一条件即为 false。 */
    public boolean canApprove(SecurityUser user, ChangeDocVO doc) {
        if (user == null || doc == null || doc.getId() == null || !"pending".equals(doc.getStatus())) return false;
        if (inWorkflow(user, doc.getId())) {
            return workflowRuntimeFacade.findCandidateTaskId(user, ChangeDocWorkflowAdapter.BUSINESS_TYPE,
                String.valueOf(doc.getId())).isPresent();
        }
        return hasPermission(user, APPROVE_PERMISSION) && accessPolicy.canEdit(user, doc.getId());
    }

    private ChangeDocVO approveInWorkflow(SecurityUser user, Long id, String comment, boolean approved) {
        accessPolicy.requireViewable(user, id, false);
        if (!approved && !StringUtils.hasText(comment)) {
            throw BusinessException.badRequest("CHANGE_DOC_COMMENT_REQUIRED", "退回时请填写意见");
        }
        String taskId = workflowRuntimeFacade.findCandidateTaskId(user, ChangeDocWorkflowAdapter.BUSINESS_TYPE,
                String.valueOf(id))
            .orElseThrow(() -> BusinessException.forbidden("CHANGE_DOC_NOT_APPROVER", "您不是这张变更文档的当前审批人"));
        workflowRuntimeFacade.completeTask(WorkflowTaskCompleteCommand.builder()
            .tenantId(user.getTenantId())
            .taskId(taskId)
            .operatorId(user.getUserId())
            .approved(approved)
            .comment(comment)
            .build());
        return changeDocService.get(user, id, false);
    }

    private boolean inWorkflow(SecurityUser user, Long id) {
        return workflowRuntimeFacade.hasRunningBusinessProcess(user.getTenantId(),
            ChangeDocWorkflowAdapter.BUSINESS_TYPE, String.valueOf(id));
    }

    private static boolean hasPermission(SecurityUser user, String permission) {
        return user.getPermissions() != null && user.getPermissions().contains(permission);
    }

    @Transactional
    public void purgeRemediationTest(SecurityUser user, Long id, String remediationRunId) {
        changeDocService.validateRemediationTest(user, id, remediationRunId);
        workflowRuntimeFacade.purgeBusinessProcessForRemediation(user.getTenantId(),
            ChangeDocWorkflowAdapter.BUSINESS_TYPE, String.valueOf(id));
        notificationMapper.selectList(new LambdaQueryWrapper<NotificationMessage>()
                .eq(NotificationMessage::getTenantId, user.getTenantId())
                .eq(NotificationMessage::getRefType, ChangeDocWorkflowAdapter.BUSINESS_TYPE)
                .eq(NotificationMessage::getRefId, id))
            .forEach(notification -> notificationMapper.deleteById(notification.getId()));
        changeDocService.purgeRemediationTest(user, id, remediationRunId);
    }

    private void startIfConfigured(SecurityUser user, Long id) {
        String tenantId = user.getTenantId();
        String businessType = ChangeDocWorkflowAdapter.BUSINESS_TYPE;
        if (bindingService.getActiveBinding(tenantId, businessType) == null) {
            if (bindingService.hasBindingHistory(tenantId, businessType)) {
                throw new IllegalStateException("变更文档未配置启用的流程绑定");
            }
            return;
        }
        workflowRuntimeFacade.startBusinessProcess(WorkflowStartCommand.builder()
            .tenantId(tenantId)
            .businessType(businessType)
            .businessId(String.valueOf(id))
            .submitterId(user.getUserId())
            .build());
    }
}
