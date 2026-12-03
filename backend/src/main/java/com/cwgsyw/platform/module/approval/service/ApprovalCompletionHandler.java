package com.cwgsyw.platform.module.approval.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.cwgsyw.platform.module.approval.entity.ApprovalAction;
import com.cwgsyw.platform.module.approval.entity.ApprovalRound;
import com.cwgsyw.platform.module.approval.mapper.ApprovalRoundMapper;
import com.cwgsyw.platform.module.task.automation.TaskLifecycleEvent;
import com.cwgsyw.platform.module.task.metric.TaskMetricService;
import com.cwgsyw.platform.module.task.notification.TaskNotificationOutbox;
import com.cwgsyw.platform.module.task.runtime.entity.TaskDraft;
import com.cwgsyw.platform.module.task.runtime.entity.TaskEvent;
import com.cwgsyw.platform.module.task.runtime.entity.TaskInstance;
import com.cwgsyw.platform.module.task.runtime.entity.TaskSubmission;
import com.cwgsyw.platform.module.task.runtime.entity.TaskSubmissionAttachment;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskDraftMapper;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskEventMapper;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskFieldFactMapper;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskInstanceMapper;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskSubmissionAttachmentMapper;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskSubmissionMapper;
import com.cwgsyw.platform.module.task.runtime.service.TaskDraftAttachmentService;
import com.cwgsyw.platform.module.workflow.event.WorkflowCompletedEvent;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 审批流程结束后的任务回写：通过、退回修改、终止。
 * 由 {@link ApprovalRuntimeService} 拆出，行为保持不变；事务由调用方
 * {@link ApprovalRuntimeService#onWorkflowCompleted(WorkflowCompletedEvent)} 提供。
 */
final class ApprovalCompletionHandler {
    private final ApprovalRoundMapper roundMapper;
    private final TaskSubmissionMapper submissionMapper;
    private final TaskInstanceMapper taskMapper;
    private final TaskSubmissionAttachmentMapper submissionAttachmentMapper;
    private final TaskDraftMapper draftMapper;
    private final TaskFieldFactMapper factMapper;
    private final TaskEventMapper eventMapper;
    private final TaskMetricService metricService;
    private final TaskDraftAttachmentService attachmentService;
    private final TaskNotificationOutbox notificationOutbox;
    private final ApplicationEventPublisher eventPublisher;
    private final ApprovalRecords records;

    ApprovalCompletionHandler(ApprovalRoundMapper roundMapper, TaskSubmissionMapper submissionMapper,
                              TaskInstanceMapper taskMapper, TaskSubmissionAttachmentMapper submissionAttachmentMapper,
                              TaskDraftMapper draftMapper, TaskFieldFactMapper factMapper,
                              TaskEventMapper eventMapper, TaskMetricService metricService,
                              TaskDraftAttachmentService attachmentService,
                              TaskNotificationOutbox notificationOutbox,
                              ApplicationEventPublisher eventPublisher, ApprovalRecords records) {
        this.roundMapper = roundMapper;
        this.submissionMapper = submissionMapper;
        this.taskMapper = taskMapper;
        this.submissionAttachmentMapper = submissionAttachmentMapper;
        this.draftMapper = draftMapper;
        this.factMapper = factMapper;
        this.eventMapper = eventMapper;
        this.metricService = metricService;
        this.attachmentService = attachmentService;
        this.notificationOutbox = notificationOutbox;
        this.eventPublisher = eventPublisher;
        this.records = records;
    }

    void handle(WorkflowCompletedEvent event) {
        ApprovalRound round = roundMapper.lockByProcessInstanceId(event.getTenantId(), event.getProcessInstanceId());
        if (round == null) throw new IllegalStateException("审批轮次不存在");
        if (round.getEndedAt() != null) return;
        TaskSubmission submission = records.requireSubmission(event.getTenantId(), round.getSubmissionId());
        TaskInstance task = taskMapper.lockById(event.getTenantId(), round.getTaskId());
        if (task == null) throw new IllegalStateException("审批关联任务不存在");
        ApprovalAction latest = records.latestAction(round.getTenantId(), round.getId());
        LocalDateTime completedAt = event.getCompletedAt() == null ? LocalDateTime.now() : event.getCompletedAt();
        if (event.isApproved()) approve(round, submission, task, completedAt);
        else if (latest != null && "terminate".equals(latest.getAction())) terminate(round, submission, task, latest, completedAt);
        else returnForChanges(round, submission, task, latest, completedAt);
    }

    private void approve(ApprovalRound round, TaskSubmission submission, TaskInstance task, LocalDateTime now) {
        round.setStatus("approved");
        round.setResult("approved");
        round.setEndedAt(now);
        roundMapper.updateById(round);
        submission.setStatus("approved");
        submission.setEffective(true);
        submissionMapper.updateById(submission);
        factMapper.deactivateTaskFacts(task.getTenantId(), task.getId(), now);
        factMapper.activateSubmissionFacts(task.getTenantId(), submission.getId(), now);
        metricService.activateSubmission(task.getTenantId(), task.getId(), submission.getId(), now);
        task.setExecutionStatus("completed");
        task.setApprovalStatus("approved");
        task.setCurrentSubmissionId(submission.getId());
        task.setCurrentApprovalRoundId(round.getId());
        task.setCompletedAt(now);
        task.setUpdatedBy(records.latestApprover(round));
        taskMapper.updateById(task);
        event(task, "approval_approved", records.latestApprover(round), Map.of("roundId", round.getId(),
            "submissionId", submission.getId()));
        notifyAssignee(task, submission, round, "approval_approved", "approved");
        eventPublisher.publishEvent(new TaskLifecycleEvent(task.getTenantId(), "submission_approved",
            task.getId(), submission.getId(), now));
        eventPublisher.publishEvent(new TaskLifecycleEvent(task.getTenantId(), "task_completed",
            task.getId(), submission.getId(), now));
    }

    private void returnForChanges(ApprovalRound round, TaskSubmission submission, TaskInstance task,
                                  ApprovalAction latest, LocalDateTime now) {
        if (latest == null || !"return_for_changes".equals(latest.getAction())) {
            throw new IllegalStateException("审批流程未记录退回动作");
        }
        round.setStatus("changes_requested");
        round.setResult("changes_requested");
        round.setEndedAt(now);
        roundMapper.updateById(round);
        submission.setStatus("changes_requested");
        submission.setEffective(false);
        submissionMapper.updateById(submission);
        factMapper.deactivateTaskFacts(task.getTenantId(), task.getId(), now);
        metricService.deactivateTask(task.getTenantId(), task.getId(), now);
        int revision = (task.getCurrentDraftRevision() == null ? 0 : task.getCurrentDraftRevision()) + 1;
        List<TaskSubmissionAttachment> frozen = submissionAttachmentMapper.selectList(
            new LambdaQueryWrapper<TaskSubmissionAttachment>()
                .eq(TaskSubmissionAttachment::getTenantId, task.getTenantId())
                .eq(TaskSubmissionAttachment::getSubmissionId, submission.getId()));
        Map<String, List<Long>> restoredAttachments = attachmentService.restoreFromSubmission(
            task.getTenantId(), task.getId(), revision, frozen);
        Map<String, Object> restoredFormData = ApprovalViewAssembler.copy(submission.getFormData());
        restoredAttachments.forEach(restoredFormData::put);
        TaskDraft draft = new TaskDraft();
        draft.setTenantId(task.getTenantId());
        draft.setTaskId(task.getId());
        draft.setRevision(revision);
        draft.setFormData(restoredFormData);
        draft.setCreatedBy(task.getAssigneeId());
        draft.setCreatedAt(now);
        draft.setUpdatedAt(now);
        draftMapper.insert(draft);
        task.setExecutionStatus("changes_requested");
        task.setApprovalStatus("changes_requested");
        task.setCurrentDraftRevision(revision);
        task.setCurrentApprovalRoundId(round.getId());
        task.setUpdatedBy(latest.getApproverId());
        taskMapper.updateById(task);
        event(task, "approval_returned", latest.getApproverId(), Map.of("roundId", round.getId(),
            "submissionId", submission.getId(), "comment", latest.getComment(), "draftRevision", revision));
        notifyAssignee(task, submission, round, "approval_returned", latest.getComment());
    }

    private void terminate(ApprovalRound round, TaskSubmission submission, TaskInstance task,
                           ApprovalAction latest, LocalDateTime now) {
        round.setStatus("terminated");
        round.setResult("terminated");
        round.setEndedAt(now);
        roundMapper.updateById(round);
        submission.setStatus("terminated");
        submission.setEffective(false);
        submissionMapper.updateById(submission);
        factMapper.deactivateTaskFacts(task.getTenantId(), task.getId(), now);
        metricService.deactivateTask(task.getTenantId(), task.getId(), now);
        task.setExecutionStatus("cancelled");
        task.setApprovalStatus("terminated");
        task.setCancelledAt(now);
        task.setCancelReason(latest.getComment());
        task.setUpdatedBy(latest.getApproverId());
        taskMapper.updateById(task);
        event(task, "approval_terminated", latest.getApproverId(), Map.of("roundId", round.getId(),
            "submissionId", submission.getId(), "comment", latest.getComment()));
        notifyAssignee(task, submission, round, "approval_terminated", latest.getComment());
    }

    private void event(TaskInstance task, String type, Long operatorId, Map<String, Object> data) {
        TaskEvent event = new TaskEvent();
        event.setTenantId(task.getTenantId());
        event.setTaskId(task.getId());
        event.setEventType(type);
        event.setOperatorId(operatorId);
        event.setEventData(data);
        event.setCreatedAt(LocalDateTime.now());
        eventMapper.insert(event);
    }

    private void notifyAssignee(TaskInstance task, TaskSubmission submission, ApprovalRound round,
                                String eventType, String message) {
        if (task.getAssigneeId() == null) return;
        notificationOutbox.enqueue(task.getTenantId(), task.getId(), submission.getId(), round.getId(), eventType,
            task.getAssigneeId(), "notification", "task:" + task.getId() + ':' + eventType + ':' + round.getId(),
            Map.of("title", task.getTitle(), "message", message == null ? "" : message,
                "refType", "task", "refId", task.getId()), LocalDateTime.now());
    }
}
