package com.cwgsyw.platform.module.approval.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.cwgsyw.platform.module.approval.dto.ApprovalActionVO;
import com.cwgsyw.platform.module.approval.dto.ApprovalRoundVO;
import com.cwgsyw.platform.module.approval.dto.ApprovalTaskSummaryVO;
import com.cwgsyw.platform.module.approval.entity.ApprovalAction;
import com.cwgsyw.platform.module.approval.entity.ApprovalRound;
import com.cwgsyw.platform.module.approval.mapper.ApprovalActionMapper;
import com.cwgsyw.platform.module.approval.workflow.ApprovalWorkflowTask;
import com.cwgsyw.platform.module.task.runtime.dto.TaskSubmissionAttachmentVO;
import com.cwgsyw.platform.module.task.runtime.entity.TaskInstance;
import com.cwgsyw.platform.module.task.runtime.entity.TaskSubmissionAttachment;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskSubmissionAttachmentMapper;
import com.cwgsyw.platform.module.task.template.dto.TaskFieldDefinition;
import com.cwgsyw.platform.module.task.template.form.RepeatingTableSupport;
import com.cwgsyw.platform.module.task.template.form.TemplateFormRuntime;
import com.cwgsyw.platform.module.task.template.service.TaskTemplateService;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 审批轮次、审批动作、待办摘要的视图组装，以及字段和附件的可见性判断。
 * 由 {@link ApprovalRuntimeService} 拆出，行为保持不变。
 */
final class ApprovalViewAssembler {
    private final ApprovalActionMapper actionMapper;
    private final TaskSubmissionAttachmentMapper submissionAttachmentMapper;
    private final TaskTemplateService templateService;
    private final TemplateFormRuntime formRuntime;

    ApprovalViewAssembler(ApprovalActionMapper actionMapper,
                          TaskSubmissionAttachmentMapper submissionAttachmentMapper,
                          TaskTemplateService templateService, TemplateFormRuntime formRuntime) {
        this.actionMapper = actionMapper;
        this.submissionAttachmentMapper = submissionAttachmentMapper;
        this.templateService = templateService;
        this.formRuntime = formRuntime;
    }

    ApprovalTaskSummaryVO summary(TaskInstance task, ApprovalWorkflowTask workflowTask) {
        boolean overdue = Boolean.TRUE.equals(task.getOverdue()) || task.getDueAt() != null
            && task.getDueAt().isBefore(LocalDateTime.now());
        return new ApprovalTaskSummaryVO(workflowTask.id(), task.getId(), workflowTask.submissionId(),
            workflowTask.roundId(), task.getTitle(), workflowTask.nodeKey(), workflowTask.nodeName(),
            task.getPriority(), task.getBusinessDate(), task.getDueAt(), overdue, workflowTask.createdAt());
    }

    ApprovalRoundVO toVO(ApprovalRound round) {
        List<ApprovalActionVO> actions = actionMapper.selectList(new LambdaQueryWrapper<ApprovalAction>()
            .eq(ApprovalAction::getTenantId, round.getTenantId()).eq(ApprovalAction::getRoundId, round.getId())
            .orderByAsc(ApprovalAction::getCreatedAt).orderByAsc(ApprovalAction::getId)).stream()
            .map(this::toVO).toList();
        return new ApprovalRoundVO(round.getId(), round.getTaskId(), round.getSubmissionId(),
            round.getSchemeVersionId(), round.getRoundNumber(), round.getProcessInstanceId(),
            round.getProcessDefinitionId(), round.getStatus(), round.getResult(), round.getStartedBy(),
            round.getStartedAt(), round.getEndedAt(), actions);
    }

    ApprovalRoundVO toVO(ApprovalRound round, Set<String> visibleKeys) {
        ApprovalRoundVO value = toVO(round);
        Set<Long> visibleAttachmentIds = submissionAttachmentMapper.selectList(
            new LambdaQueryWrapper<TaskSubmissionAttachment>()
                .eq(TaskSubmissionAttachment::getTenantId, round.getTenantId())
                .eq(TaskSubmissionAttachment::getSubmissionId, round.getSubmissionId()))
            .stream().filter(attachment -> canViewAttachmentKeys(visibleKeys, attachment.getFieldKey()))
            .map(TaskSubmissionAttachment::getId)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
        List<ApprovalActionVO> actions = value.actions().stream().map(action -> new ApprovalActionVO(
            action.id(), action.flowableTaskId(), action.nodeKey(), action.nodeName(), action.action(),
            action.approverId(), action.approverSnapshot(), action.comment(),
            action.fieldComments().stream()
                .filter(comment -> visibleKeys.contains(String.valueOf(comment.get("fieldKey")))).toList(),
            action.attachmentComments().stream()
                .filter(comment -> visibleAttachmentIds.contains(longValue(comment.get("attachmentId")))).toList(),
            action.createdAt())).toList();
        return new ApprovalRoundVO(value.id(), value.taskId(), value.submissionId(), value.schemeVersionId(),
            value.roundNumber(), value.processInstanceId(), value.processDefinitionId(), value.status(), value.result(),
            value.startedBy(), value.startedAt(), value.endedAt(), actions);
    }

    private ApprovalActionVO toVO(ApprovalAction action) {
        return new ApprovalActionVO(action.getId(), action.getFlowableTaskId(), action.getNodeKey(),
            action.getNodeName(), action.getAction(), action.getApproverId(), action.getApproverSnapshot(),
            action.getComment(), action.getFieldComments(), action.getAttachmentComments(), action.getCreatedAt());
    }

    List<TaskSubmissionAttachmentVO> attachments(String tenantId, Long submissionId) {
        return submissionAttachmentMapper.selectList(new LambdaQueryWrapper<TaskSubmissionAttachment>()
            .eq(TaskSubmissionAttachment::getTenantId, tenantId)
            .eq(TaskSubmissionAttachment::getSubmissionId, submissionId)
            .orderByAsc(TaskSubmissionAttachment::getUploadedAt)).stream()
            .map(value -> new TaskSubmissionAttachmentVO(value.getId(), value.getFieldKey(), value.getFileName(),
                value.getFileType(), value.getSizeBytes(), value.getChecksum(), value.getSensitive(), value.getUploadedAt()))
            .toList();
    }

    static boolean canViewAttachment(List<TaskFieldDefinition> fields, String fieldKey) {
        if (fields.stream().anyMatch(field -> field.getKey().equals(fieldKey))) return true;
        return RepeatingTableSupport.parseAttachmentFieldKey(fieldKey).map(location -> fields.stream()
            .filter(field -> field.getKey().equals(location.tableKey())).filter(RepeatingTableSupport::isTable)
            .anyMatch(field -> RepeatingTableSupport.column(field, location.columnKey())
                .map(column -> RepeatingTableSupport.ATTACHMENT_TYPES.contains(RepeatingTableSupport.string(column.get("type"))))
                .orElse(false))).orElse(false);
    }

    static boolean canViewAttachmentKeys(Set<String> visibleKeys, String fieldKey) {
        return visibleKeys.contains(fieldKey) || RepeatingTableSupport.parseAttachmentFieldKey(fieldKey)
            .map(location -> visibleKeys.contains(location.tableKey())).orElse(false);
    }

    Set<String> visibleKeys(TaskInstance task, String role) {
        return templateService.getVersion(task.getTenantId(), task.getTemplateVersionId()).getFields().stream()
            .filter(field -> formRuntime.fieldVisibleForRole(field, role))
            .filter(field -> !Boolean.TRUE.equals(field.getSensitive())
                || "executor".equals(role) || "approver".equals(role))
            .map(TaskFieldDefinition::getKey)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    static Map<String, Object> visibleValues(Map<String, Object> values, Set<String> visibleKeys) {
        Map<String, Object> visible = new LinkedHashMap<>();
        copy(values).forEach((key, value) -> {
            if (visibleKeys.contains(key)) visible.put(key, value);
        });
        return visible;
    }

    static Map<String, Object> copy(Map<String, Object> values) {
        return values == null ? Map.of() : new LinkedHashMap<>(values);
    }

    private static Long longValue(Object value) {
        if (value instanceof Number number) return number.longValue();
        try {
            return value == null ? null : Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return null;
        }
    }
}
