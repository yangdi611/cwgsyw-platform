package com.cwgsyw.platform.module.approval.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.cwgsyw.platform.common.BusinessException;
import com.cwgsyw.platform.module.approval.dto.ApprovalActionRequest;
import com.cwgsyw.platform.module.approval.dto.ApprovalAttachmentCommentRequest;
import com.cwgsyw.platform.module.approval.dto.ApprovalDefinitionRequest;
import com.cwgsyw.platform.module.approval.dto.ApprovalFieldCommentRequest;
import com.cwgsyw.platform.module.approval.entity.ApprovalAction;
import com.cwgsyw.platform.module.approval.entity.ApprovalRound;
import com.cwgsyw.platform.module.approval.entity.ApprovalSchemeVersion;
import com.cwgsyw.platform.module.approval.workflow.ApprovalWorkflowTask;
import com.cwgsyw.platform.module.task.runtime.entity.TaskInstance;
import com.cwgsyw.platform.module.task.runtime.entity.TaskSubmission;
import com.cwgsyw.platform.module.task.runtime.entity.TaskSubmissionAttachment;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskSubmissionAttachmentMapper;
import com.cwgsyw.platform.security.SecurityUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 审批动作规则：允许的动作、上一节点、意见校验和审批动作记录的构造。
 * 由 {@link ApprovalRuntimeService} 拆出，行为保持不变。
 */
final class ApprovalActionPolicy {
    static final Set<String> ACTIONS = Set.of(
        "approve", "return_for_changes", "return_previous_node", "terminate");
    private static final Set<String> COMMENT_SEVERITIES = Set.of("info", "warning", "error");

    private final ApprovalSchemeService schemeService;
    private final ObjectMapper objectMapper;
    private final TaskSubmissionAttachmentMapper submissionAttachmentMapper;
    private final ApprovalViewAssembler views;

    ApprovalActionPolicy(ApprovalSchemeService schemeService, ObjectMapper objectMapper,
                         TaskSubmissionAttachmentMapper submissionAttachmentMapper, ApprovalViewAssembler views) {
        this.schemeService = schemeService;
        this.objectMapper = objectMapper;
        this.submissionAttachmentMapper = submissionAttachmentMapper;
        this.views = views;
    }

    ApprovalAction action(SecurityUser user, ApprovalWorkflowTask workflowTask, ApprovalRound round,
                          ApprovalActionRequest request) {
        ApprovalAction action = new ApprovalAction();
        action.setTenantId(user.getTenantId());
        action.setRoundId(round.getId());
        action.setSubmissionId(round.getSubmissionId());
        action.setFlowableTaskId(workflowTask.id());
        action.setNodeKey(workflowTask.nodeKey());
        action.setNodeName(workflowTask.nodeName());
        action.setAction(request.action());
        action.setApproverId(user.getUserId());
        action.setApproverSnapshot(Map.of("userId", user.getUserId(), "username", user.getUsername(),
            "groupId", user.getGroupId() == null ? "" : user.getGroupId()));
        action.setComment(trimmed(request.comment()));
        action.setFieldComments(fieldComments(request.fieldComments()));
        action.setAttachmentComments(attachmentComments(request.attachmentComments()));
        action.setCreatedAt(LocalDateTime.now());
        return action;
    }

    void validateComments(TaskInstance task, TaskSubmission submission, ApprovalActionRequest request) {
        Set<String> fieldKeys = views.visibleKeys(task, "approver");
        for (ApprovalFieldCommentRequest comment : safe(request.fieldComments())) {
            if (!fieldKeys.contains(comment.fieldKey())) {
                throw BusinessException.badRequest("APPROVAL_FIELD_COMMENT_INVALID", "字段意见引用了不属于当前提交的字段");
            }
            if (!COMMENT_SEVERITIES.contains(comment.severity())) {
                throw BusinessException.badRequest("APPROVAL_FIELD_COMMENT_SEVERITY_INVALID", "字段意见严重级别无效");
            }
        }
        Set<Long> attachmentIds = submissionAttachmentMapper.selectList(
            new LambdaQueryWrapper<TaskSubmissionAttachment>()
                .eq(TaskSubmissionAttachment::getTenantId, submission.getTenantId())
                .eq(TaskSubmissionAttachment::getSubmissionId, submission.getId()))
            .stream().filter(attachment -> ApprovalViewAssembler.canViewAttachmentKeys(fieldKeys, attachment.getFieldKey()))
            .map(TaskSubmissionAttachment::getId).collect(java.util.stream.Collectors.toSet());
        for (ApprovalAttachmentCommentRequest comment : safe(request.attachmentComments())) {
            if (!attachmentIds.contains(comment.attachmentId())) {
                throw BusinessException.badRequest("APPROVAL_ATTACHMENT_COMMENT_INVALID", "附件意见引用了不属于当前提交的附件");
            }
        }
    }

    List<String> allowedActions(String tenantId, Long schemeVersionId, String currentNodeKey) {
        ApprovalSchemeVersion version = schemeService.requirePublishedVersion(tenantId, schemeVersionId);
        ApprovalDefinitionRequest definition = objectMapper.convertValue(version.getDefinitionConfig(), ApprovalDefinitionRequest.class);
        Set<String> configured = definition.allowedActions() == null || definition.allowedActions().isEmpty()
            ? Set.of("approve", "return_for_changes", "terminate") : definition.allowedActions();
        List<String> actions = new ArrayList<>(configured.stream().filter(ACTIONS::contains).toList());
        if (nodeIndex(definition, currentNodeKey) <= 0) actions.remove("return_previous_node");
        return actions.stream().sorted().toList();
    }

    String previousNode(String tenantId, Long schemeVersionId, String currentNodeKey) {
        ApprovalSchemeVersion version = schemeService.requirePublishedVersion(tenantId, schemeVersionId);
        ApprovalDefinitionRequest definition = objectMapper.convertValue(version.getDefinitionConfig(), ApprovalDefinitionRequest.class);
        int index = nodeIndex(definition, currentNodeKey);
        if (index <= 0) {
            throw BusinessException.badRequest("APPROVAL_PREVIOUS_NODE_UNAVAILABLE", "当前节点没有可退回的上一审批节点");
        }
        return definition.nodes().get(index - 1).key();
    }

    private int nodeIndex(ApprovalDefinitionRequest definition, String currentNodeKey) {
        if (definition.nodes() == null) return -1;
        for (int index = 0; index < definition.nodes().size(); index++) {
            if (definition.nodes().get(index).key().equals(currentNodeKey)) return index;
        }
        return -1;
    }

    private List<Map<String, Object>> fieldComments(List<ApprovalFieldCommentRequest> comments) {
        return safe(comments).stream().map(value -> Map.<String, Object>of("fieldKey", value.fieldKey(),
            "severity", value.severity(), "comment", value.comment().trim())).toList();
    }

    private List<Map<String, Object>> attachmentComments(List<ApprovalAttachmentCommentRequest> comments) {
        return safe(comments).stream().map(value -> Map.<String, Object>of("attachmentId", value.attachmentId(),
            "comment", value.comment().trim())).toList();
    }

    private static <T> List<T> safe(List<T> values) {
        return values == null ? List.of() : values;
    }

    static String trimmed(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }
}
