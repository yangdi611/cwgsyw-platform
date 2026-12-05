package com.cwgsyw.platform.module.changedoc;

import com.cwgsyw.platform.module.changedoc.dto.ChangeDocVO;
import com.cwgsyw.platform.module.notification.NotificationMapper;
import com.cwgsyw.platform.module.workflow.binding.ProcessBindingService;
import com.cwgsyw.platform.module.workflow.binding.WorkflowProcessBinding;
import com.cwgsyw.platform.module.workflow.runtime.WorkflowRuntimeFacade;
import com.cwgsyw.platform.module.workflow.runtime.WorkflowStartCommand;
import com.cwgsyw.platform.module.workflow.runtime.WorkflowTaskCompleteCommand;
import com.cwgsyw.platform.common.BusinessException;
import com.cwgsyw.platform.security.SecurityUser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ChangeDocWorkflowOrchestratorTest {
    @Mock ChangeDocService changeDocService;
    @Mock ProcessBindingService bindingService;
    @Mock WorkflowRuntimeFacade workflowRuntimeFacade;
    @Mock NotificationMapper notificationMapper;
    @Mock ChangeDocAccessPolicy accessPolicy;

    @InjectMocks ChangeDocWorkflowOrchestrator orchestrator;

    @Test
    void completeSubmitStartsExactlyOneBoundChangeDocWorkflow() {
        SecurityUser user = user();
        when(changeDocService.submit(user, 41L)).thenReturn(doc("pending"));
        when(bindingService.getActiveBinding("default", "change_doc")).thenReturn(activeBinding());

        ChangeDocVO result = orchestrator.submit(user, 41L);

        assertThat(result.getStatus()).isEqualTo("pending");
        ArgumentCaptor<WorkflowStartCommand> command = ArgumentCaptor.forClass(WorkflowStartCommand.class);
        verify(workflowRuntimeFacade).startBusinessProcess(command.capture());
        assertThat(command.getValue()).extracting(
            WorkflowStartCommand::getTenantId,
            WorkflowStartCommand::getBusinessType,
            WorkflowStartCommand::getBusinessId,
            WorkflowStartCommand::getSubmitterId)
            .containsExactly("default", "change_doc", "41", 7L);
    }

    @Test
    void submitPlanStartsWorkflowWhenDocumentFirstEntersPending() {
        SecurityUser user = user();
        when(changeDocService.submitPlan(user, 42L)).thenReturn(doc("pending"));
        when(bindingService.getActiveBinding("default", "change_doc")).thenReturn(activeBinding());

        orchestrator.submitPlan(user, 42L);

        verify(workflowRuntimeFacade).startBusinessProcess(any(WorkflowStartCommand.class));
    }

    @Test
    void noBindingHistoryPreservesDirectApprovalContract() {
        SecurityUser user = user();
        when(changeDocService.submit(user, 43L)).thenReturn(doc("pending"));
        when(bindingService.getActiveBinding("default", "change_doc")).thenReturn(null);
        when(bindingService.hasBindingHistory("default", "change_doc")).thenReturn(false);

        orchestrator.submit(user, 43L);

        verify(workflowRuntimeFacade, never()).startBusinessProcess(any());
    }

    @Test
    void disabledOrDeletedBindingRejectsNewPendingSubmission() {
        SecurityUser user = user();
        when(changeDocService.submit(user, 44L)).thenReturn(doc("pending"));
        when(bindingService.getActiveBinding("default", "change_doc")).thenReturn(null);
        when(bindingService.hasBindingHistory("default", "change_doc")).thenReturn(true);

        assertThatThrownBy(() -> orchestrator.submit(user, 44L))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("未配置启用的流程绑定");
        verify(workflowRuntimeFacade, never()).startBusinessProcess(any());
    }

    @Test
    void candidateApprovesRunningWorkflowWithoutGlobalApprovePermission() {
        SecurityUser candidate = groupUser(Set.of("change_doc:read"));
        when(workflowRuntimeFacade.hasRunningBusinessProcess("default", "change_doc", "45")).thenReturn(true);
        when(workflowRuntimeFacade.findCandidateTaskId(candidate, "change_doc", "45")).thenReturn(Optional.of("task-45"));
        when(changeDocService.get(candidate, 45L, false)).thenReturn(doc("pending"));

        orchestrator.approve(candidate, 45L, "同意", true);

        verify(accessPolicy).requireViewable(candidate, 45L, false);
        ArgumentCaptor<WorkflowTaskCompleteCommand> command = ArgumentCaptor.forClass(WorkflowTaskCompleteCommand.class);
        verify(workflowRuntimeFacade).completeTask(command.capture());
        assertThat(command.getValue()).extracting(WorkflowTaskCompleteCommand::getTenantId,
                WorkflowTaskCompleteCommand::getTaskId, WorkflowTaskCompleteCommand::getOperatorId,
                WorkflowTaskCompleteCommand::isApproved, WorkflowTaskCompleteCommand::getComment)
            .containsExactly("default", "task-45", 8L, true, "同意");
        verify(changeDocService, never()).lockPendingForWorkflowDecision(any(), any());
        verify(changeDocService, never()).approve(any(), any(), any(), anyBoolean());
    }

    @Test
    void nonCandidateCannotApproveRunningWorkflow() {
        SecurityUser member = groupUser(Set.of("change_doc:read", "change_doc:approve"));
        when(workflowRuntimeFacade.hasRunningBusinessProcess("default", "change_doc", "45")).thenReturn(true);
        when(workflowRuntimeFacade.findCandidateTaskId(member, "change_doc", "45")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> orchestrator.approve(member, 45L, "同意", true))
            .isInstanceOf(BusinessException.class)
            .satisfies(error -> assertThat(((BusinessException) error).getErrorCode()).isEqualTo("CHANGE_DOC_NOT_APPROVER"));
        verify(workflowRuntimeFacade, never()).completeTask(any());
    }

    @Test
    void rejectingInWorkflowRequiresComment() {
        SecurityUser candidate = groupUser(Set.of("change_doc:read"));
        when(workflowRuntimeFacade.hasRunningBusinessProcess("default", "change_doc", "45")).thenReturn(true);

        assertThatThrownBy(() -> orchestrator.approve(candidate, 45L, "  ", false))
            .isInstanceOf(BusinessException.class)
            .satisfies(error -> assertThat(((BusinessException) error).getErrorCode()).isEqualTo("CHANGE_DOC_COMMENT_REQUIRED"));
        verify(workflowRuntimeFacade, never()).completeTask(any());
    }

    @Test
    void directApprovalStillRequiresGlobalApprovePermission() {
        SecurityUser member = groupUser(Set.of("change_doc:read"));
        when(workflowRuntimeFacade.hasRunningBusinessProcess("default", "change_doc", "47")).thenReturn(false);

        assertThatThrownBy(() -> orchestrator.approve(member, 47L, "ok", true))
            .isInstanceOf(BusinessException.class)
            .satisfies(error -> assertThat(((BusinessException) error).getErrorCode()).isEqualTo("CHANGE_DOC_APPROVE_DENIED"));
        verify(changeDocService, never()).lockPendingForWorkflowDecision(any(), any());
        verify(changeDocService, never()).approve(any(), any(), any(), anyBoolean());
    }

    @Test
    void legacyApprovalLocksDocumentAndRechecksUnifiedWorkflow() {
        SecurityUser approver = groupUser(Set.of("change_doc:approve"));
        when(workflowRuntimeFacade.hasRunningBusinessProcess("default", "change_doc", "47")).thenReturn(false);
        when(changeDocService.approve(approver, 47L, "ok", true)).thenReturn(doc("approved"));

        orchestrator.approve(approver, 47L, "ok", true);

        InOrder order = inOrder(changeDocService, workflowRuntimeFacade);
        order.verify(workflowRuntimeFacade).hasRunningBusinessProcess("default", "change_doc", "47");
        order.verify(changeDocService).lockPendingForWorkflowDecision(approver, 47L);
        order.verify(workflowRuntimeFacade).hasRunningBusinessProcess("default", "change_doc", "47");
        order.verify(changeDocService).approve(approver, 47L, "ok", true);
        verify(workflowRuntimeFacade, never()).completeTask(any());
    }

    @Test
    void workflowStartedWhileLockingCannotBeApprovedDirectly() {
        SecurityUser approver = groupUser(Set.of("change_doc:approve"));
        when(workflowRuntimeFacade.hasRunningBusinessProcess("default", "change_doc", "47")).thenReturn(false, true);

        assertThatThrownBy(() -> orchestrator.approve(approver, 47L, "ok", true))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("当前审批人");
        verify(changeDocService, never()).approve(any(), any(), any(), anyBoolean());
    }

    @Test
    void canApproveFollowsWorkflowCandidateOrLegacyPermission() {
        SecurityUser candidate = groupUser(Set.of("change_doc:read"));
        ChangeDocVO pending = doc("pending");
        pending.setId(45L);
        when(workflowRuntimeFacade.hasRunningBusinessProcess("default", "change_doc", "45")).thenReturn(true, false, false);
        when(workflowRuntimeFacade.findCandidateTaskId(candidate, "change_doc", "45")).thenReturn(Optional.of("task-45"));
        assertThat(orchestrator.canApprove(candidate, pending)).isTrue();

        // 未进入流程：需要全局审批权限，并且满足编辑规则
        assertThat(orchestrator.canApprove(candidate, pending)).isFalse();
        SecurityUser approver = groupUser(Set.of("change_doc:approve"));
        when(accessPolicy.canEdit(approver, 45L)).thenReturn(true);
        assertThat(orchestrator.canApprove(approver, pending)).isTrue();

        ChangeDocVO approved = doc("approved");
        approved.setId(45L);
        assertThat(orchestrator.canApprove(approver, approved)).isFalse();
    }

    @Test
    void remediationCleanupRemovesWorkflowBeforeBusinessDocument() {
        SecurityUser user = user();
        when(notificationMapper.selectList(any())).thenReturn(List.of());

        orchestrator.purgeRemediationTest(user, 46L, "REM_P1_073_marker");

        verify(changeDocService).validateRemediationTest(user, 46L, "REM_P1_073_marker");
        verify(workflowRuntimeFacade).purgeBusinessProcessForRemediation("default", "change_doc", "46");
        verify(changeDocService).purgeRemediationTest(user, 46L, "REM_P1_073_marker");
    }

    private WorkflowProcessBinding activeBinding() {
        WorkflowProcessBinding binding = new WorkflowProcessBinding();
        binding.setEnabled(true);
        return binding;
    }

    private ChangeDocVO doc(String status) {
        ChangeDocVO doc = new ChangeDocVO();
        doc.setStatus(status);
        return doc;
    }

    /** 普通组成员（非管理员范围），用于验证“流程候选人不需要全局审批权限”。 */
    private SecurityUser groupUser(Set<String> permissions) {
        return new SecurityUser(8L, "security-member", "", "default", 3L, "group", permissions);
    }

    private SecurityUser user() {
        return new SecurityUser(7L, "submitter", "", "default", 1L, "platform", Set.of());
    }
}
