package com.cwgsyw.platform.module.workflow.participant;

import com.cwgsyw.platform.module.org.UserGroupMembershipMapper;
import org.flowable.common.engine.api.delegate.event.FlowableEngineEventType;
import org.flowable.common.engine.api.delegate.event.FlowableEntityEvent;
import org.flowable.common.engine.api.delegate.event.FlowableEventListener;
import org.flowable.identitylink.service.impl.persistence.entity.IdentityLinkEntity;
import org.flowable.task.service.impl.persistence.entity.TaskEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ApprovalParticipantTaskListenerTest {
    @Mock ApprovalParticipantService participantService;
    @Mock UserGroupMembershipMapper membershipMapper;

    @Test
    @SuppressWarnings("unchecked")
    void assigneeCandidateUsersAndExpandedGroupsAreRecordedAsCandidates() {
        TaskEntity task = task("", Map.of("tenantId", "default", "businessType", "change_doc", "businessId", "90"));
        when(task.getAssignee()).thenReturn("11");
        List<IdentityLinkEntity> links = List.of(
            link("candidate", "12", null),
            link("candidate", null, "group_9"),
            link("candidate", null, "role_auditor"),
            link("candidate", null, "unknown_token"),
            link("participant", "99", null));
        when(task.getIdentityLinks()).thenReturn(links);
        when(membershipMapper.findUserIdsByGroup("default", 9L)).thenReturn(List.of(21L, 22L));
        when(participantService.userIdsWithRole("default", "auditor")).thenReturn(List.of(31L, 11L));

        listener().onEvent(created(task));

        ArgumentCaptor<Collection<Long>> users = ArgumentCaptor.forClass(Collection.class);
        verify(participantService).record(eq("default"), eq("change_doc"), eq("90"), users.capture(),
            eq(ApprovalParticipantService.ROLE_CANDIDATE));
        assertThat(users.getValue()).containsExactly(11L, 12L, 21L, 22L, 31L);
    }

    @Test
    void taskTenantWinsOverTheProcessVariable() {
        TaskEntity task = task("tenant-b", Map.of("tenantId", "tenant-a", "businessType", "task_submission",
            "businessId", "501"));
        when(task.getAssignee()).thenReturn("101");

        listener().onEvent(created(task));

        verify(participantService).record(eq("tenant-b"), eq("task_submission"), eq("501"), anyCollection(),
            eq(ApprovalParticipantService.ROLE_CANDIDATE));
    }

    @Test
    void processesWithoutBusinessVariablesAreSkipped() {
        TaskEntity task = task("", Map.of("tenantId", "default"));
        when(task.getAssignee()).thenReturn("11");

        listener().onEvent(created(task));

        verify(participantService, never()).record(anyString(), anyString(), anyString(), anyCollection(), anyString());
    }

    @Test
    void otherEventsAreIgnoredAndRecordingFailuresDoNotBreakTheProcess() {
        FlowableEntityEvent completed = mock(FlowableEntityEvent.class);
        when(completed.getType()).thenReturn(FlowableEngineEventType.TASK_COMPLETED);
        listener().onEvent(completed);
        verify(participantService, never()).record(anyString(), anyString(), anyString(), anyCollection(), anyString());

        TaskEntity task = task("", Map.of("tenantId", "default", "businessType", "change_doc", "businessId", "90"));
        when(task.getAssignee()).thenReturn("11");
        doThrow(new IllegalStateException("db down")).when(participantService)
            .record(anyString(), anyString(), anyString(), anyCollection(), anyString());
        ApprovalParticipantTaskListener listener = listener();
        assertThatCode(() -> listener.onEvent(created(task))).doesNotThrowAnyException();
        assertThat(listener.isFailOnException()).isFalse();
    }

    @Test
    void engineConfigurerRegistersTheListenerOnceForTaskCreated() {
        FlowableEventListener listener = listener();
        FlowableEventListener existing = mock(FlowableEventListener.class);
        Map<String, List<FlowableEventListener>> current = new HashMap<>();
        current.put("TASK_CREATED", List.of(existing));
        List<Map<String, List<FlowableEventListener>>> applied = new ArrayList<>();

        ApprovalParticipantEngineConfigurer.register(current, applied::add, listener);
        ApprovalParticipantEngineConfigurer.register(applied.get(0), applied::add, listener);

        assertThat(applied.get(1).get("TASK_CREATED")).containsExactly(existing, listener);
    }

    private ApprovalParticipantTaskListener listener() {
        return new ApprovalParticipantTaskListener(participantService, membershipMapper);
    }

    private static TaskEntity task(String tenantId, Map<String, Object> variables) {
        TaskEntity task = mock(TaskEntity.class);
        when(task.getId()).thenReturn("task-1");
        when(task.getTenantId()).thenReturn(tenantId);
        when(task.getVariable(any(String.class))).thenAnswer(call -> variables.get(call.<String>getArgument(0)));
        when(task.getIdentityLinks()).thenReturn(List.of());
        return task;
    }

    private static IdentityLinkEntity link(String type, String userId, String groupId) {
        IdentityLinkEntity link = mock(IdentityLinkEntity.class);
        when(link.getType()).thenReturn(type);
        when(link.getUserId()).thenReturn(userId);
        when(link.getGroupId()).thenReturn(groupId);
        return link;
    }

    private static FlowableEntityEvent created(TaskEntity task) {
        FlowableEntityEvent event = mock(FlowableEntityEvent.class);
        when(event.getType()).thenReturn(FlowableEngineEventType.TASK_CREATED);
        when(event.getEntity()).thenReturn(task);
        return event;
    }
}
