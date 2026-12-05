package com.cwgsyw.platform.module.workflow.runtime;

import com.cwgsyw.platform.module.org.ActiveGroupReferenceValidator;
import com.cwgsyw.platform.module.user.UserMapper;
import com.cwgsyw.platform.module.workflow.adapter.BusinessWorkflowAdapter;
import com.cwgsyw.platform.module.workflow.adapter.BusinessWorkflowAdapterRegistry;
import com.cwgsyw.platform.module.workflow.binding.ProcessBindingService;
import com.cwgsyw.platform.module.workflow.event.WorkflowBusinessInstanceMapper;
import com.cwgsyw.platform.module.workflow.identity.ApprovalIdentityService;
import com.cwgsyw.platform.module.workflow.identity.ApprovalIdentityService.GroupScope;
import com.cwgsyw.platform.module.workflow.participant.ApprovalParticipantService;
import com.cwgsyw.platform.module.workflow.template.TemplateApproverResolver;
import com.cwgsyw.platform.security.SecurityUser;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RepositoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.engine.runtime.ProcessInstance;
import org.flowable.engine.runtime.ProcessInstanceQuery;
import org.flowable.task.api.Task;
import org.flowable.task.api.TaskQuery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** YAN-132：流程中的审批由候选人完成；其他租户拿到任务 ID 也处理不了；完成审批的人记为参与人。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WorkflowRuntimeFacadeApprovalTest {
    @Mock RuntimeService runtimeService;
    @Mock TaskService taskService;
    @Mock RepositoryService repositoryService;
    @Mock HistoryService historyService;
    @Mock ProcessBindingService bindingService;
    @Mock BusinessWorkflowAdapterRegistry adapterRegistry;
    @Mock WorkflowBusinessInstanceMapper businessInstanceMapper;
    @Mock UserMapper userMapper;
    @Mock TemplateApproverResolver approverResolver;
    @Mock ActiveGroupReferenceValidator activeGroupReferenceValidator;
    @Mock ApprovalIdentityService identityService;
    @Mock ApprovalParticipantService participantService;
    @Mock BusinessWorkflowAdapter adapter;

    @InjectMocks WorkflowRuntimeFacadeImpl facade;

    private final SecurityUser candidate = new SecurityUser(8L, "security-member", "", "default", 3L, "group",
        Set.of("change_doc:read"));

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void candidateCompletesTaskAndIsRecordedAsApprover() {
        Task task = task("task-1", null);
        signIn(candidate);
        runningProcess("change_doc:90");
        when(identityService.belongsToTenant("default", task)).thenReturn(true);
        when(identityService.isCandidate(task, candidate, GroupScope.MEMBERSHIPS_AND_SCOPE)).thenReturn(true);
        when(adapterRegistry.find("change_doc")).thenReturn(Optional.of(adapter));
        when(adapter.canApprove("default", "90", candidate)).thenReturn(true);

        facade.completeTask(command("default", "task-1"));

        verify(taskService).claim("task-1", "8");
        verify(taskService).complete(any(), anyMap());
        verify(participantService).record("default", "change_doc", "90", 8L, ApprovalParticipantService.ROLE_APPROVER);
    }

    @Test
    void userOfAnotherTenantCannotCompleteATaskEvenWithItsId() {
        Task task = task("task-1", null);
        SecurityUser outsider = new SecurityUser(8L, "outsider", "", "other-tenant", 3L, "group", Set.of());
        signIn(outsider);
        when(identityService.belongsToTenant("other-tenant", task)).thenReturn(false);

        assertThatThrownBy(() -> facade.completeTask(command("other-tenant", "task-1")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("任务不存在");
        verify(taskService, never()).claim(anyString(), anyString());
        verify(taskService, never()).complete(any(), anyMap());
        verify(participantService, never()).record(anyString(), anyString(), anyString(), any(Long.class), anyString());
    }

    @Test
    void businessStateCheckFailureBlocksCompletion() {
        Task task = task("task-1", null);
        signIn(candidate);
        runningProcess("change_doc:90");
        when(identityService.belongsToTenant("default", task)).thenReturn(true);
        when(identityService.isCandidate(task, candidate, GroupScope.MEMBERSHIPS_AND_SCOPE)).thenReturn(true);
        when(adapterRegistry.find("change_doc")).thenReturn(Optional.of(adapter));
        when(adapter.canApprove("default", "90", candidate)).thenReturn(false);

        assertThatThrownBy(() -> facade.completeTask(command("default", "task-1")))
            .isInstanceOf(IllegalArgumentException.class);
        verify(taskService, never()).complete(any(), anyMap());
    }

    @Test
    void candidateTaskLookupPrefersTheUsersClaimedTaskAndSkipsTasksClaimedByOthers() {
        when(adapterRegistry.find("change_doc")).thenReturn(Optional.of(adapter));
        when(adapter.buildBusinessKey("90")).thenReturn("change_doc:90");
        Task claimedByOther = task("task-a", "99");
        Task open = task("task-b", null);
        Task mine = task("task-c", "8");
        when(identityService.candidateTasksForBusiness(candidate, GroupScope.MEMBERSHIPS_AND_SCOPE, "change_doc:90"))
            .thenReturn(List.of(claimedByOther, open, mine));

        assertThat(facade.findCandidateTaskId(candidate, "change_doc", "90")).contains("task-c");

        when(identityService.candidateTasksForBusiness(candidate, GroupScope.MEMBERSHIPS_AND_SCOPE, "change_doc:90"))
            .thenReturn(List.of(claimedByOther, open));
        assertThat(facade.findCandidateTaskId(candidate, "change_doc", "90")).contains("task-b");

        when(identityService.candidateTasksForBusiness(candidate, GroupScope.MEMBERSHIPS_AND_SCOPE, "change_doc:90"))
            .thenReturn(List.of(claimedByOther));
        assertThat(facade.findCandidateTaskId(candidate, "change_doc", "90")).isEmpty();
    }

    private Task task(String id, String assignee) {
        Task task = mock(Task.class);
        when(task.getId()).thenReturn(id);
        when(task.getAssignee()).thenReturn(assignee);
        when(task.getProcessInstanceId()).thenReturn("pi-" + id);
        TaskQuery query = mock(TaskQuery.class, RETURNS_SELF);
        when(query.singleResult()).thenReturn(task);
        when(taskService.createTaskQuery()).thenReturn(query);
        return task;
    }

    private void runningProcess(String businessKey) {
        ProcessInstance process = mock(ProcessInstance.class);
        when(process.getBusinessKey()).thenReturn(businessKey);
        when(process.isSuspended()).thenReturn(false);
        ProcessInstanceQuery query = mock(ProcessInstanceQuery.class, RETURNS_SELF);
        when(query.singleResult()).thenReturn(process);
        when(runtimeService.createProcessInstanceQuery()).thenReturn(query);
    }

    private static void signIn(SecurityUser user) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(user, null, List.of()));
    }

    private static WorkflowTaskCompleteCommand command(String tenantId, String taskId) {
        return WorkflowTaskCompleteCommand.builder().tenantId(tenantId).taskId(taskId).operatorId(8L)
            .approved(true).comment("同意").build();
    }
}
