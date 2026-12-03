package com.cwgsyw.platform.module.approval.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.cwgsyw.platform.common.AuditLogMapper;
import com.cwgsyw.platform.common.BusinessException;
import com.cwgsyw.platform.common.entity.AuditLog;
import com.cwgsyw.platform.common.PageResult;
import com.cwgsyw.platform.module.approval.dto.ApprovalActionRequest;
import com.cwgsyw.platform.module.approval.dto.ApprovalRoundVO;
import com.cwgsyw.platform.module.approval.dto.ApprovalTaskDetailVO;
import com.cwgsyw.platform.module.approval.dto.ApprovalTaskSummaryVO;
import com.cwgsyw.platform.module.approval.entity.ApprovalAction;
import com.cwgsyw.platform.module.approval.entity.ApprovalRound;
import com.cwgsyw.platform.module.approval.entity.ApprovalSchemeVersion;
import com.cwgsyw.platform.module.approval.mapper.ApprovalActionMapper;
import com.cwgsyw.platform.module.approval.mapper.ApprovalRoundMapper;
import com.cwgsyw.platform.module.approval.workflow.ApprovalWorkflowStart;
import com.cwgsyw.platform.module.approval.workflow.ApprovalWorkflowTask;
import com.cwgsyw.platform.module.approval.workflow.TaskApprovalWorkflowPort;
import com.cwgsyw.platform.module.task.notification.TaskNotificationOutbox;
import com.cwgsyw.platform.module.task.metric.TaskMetricService;
import com.cwgsyw.platform.module.task.runtime.entity.TaskInstance;
import com.cwgsyw.platform.module.task.runtime.entity.TaskSubmission;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskDraftMapper;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskEventMapper;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskFieldFactMapper;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskInstanceMapper;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskSubmissionAttachmentMapper;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskSubmissionMapper;
import com.cwgsyw.platform.module.task.runtime.service.TaskDraftAttachmentService;
import com.cwgsyw.platform.module.task.runtime.service.TaskVisibilityService;
import com.cwgsyw.platform.module.task.template.dto.TaskFieldDefinition;
import com.cwgsyw.platform.module.task.template.dto.TaskTemplateVersionVO;
import com.cwgsyw.platform.module.task.template.form.TemplateFormRuntime;
import com.cwgsyw.platform.module.task.template.service.TaskTemplateService;
import com.cwgsyw.platform.module.user.UserMapper;
import com.cwgsyw.platform.module.user.entity.User;
import com.cwgsyw.platform.module.workflow.event.WorkflowCompletedEvent;
import com.cwgsyw.platform.security.SecurityUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 任务审批运行时的对外入口：启动轮次、待办与详情查询、审批动作、流程结束回写。
 *
 * <p>YAN-128 起，私有职责拆到同包的 {@link ApprovalAccess}、{@link ApprovalRecords}、
 * {@link ApprovalViewAssembler}、{@link ApprovalActionPolicy}、{@link ApprovalCompletionHandler}。
 * 构造函数签名、公开方法和事务边界保持不变。
 */
@Service
public class ApprovalRuntimeService implements ApprovalApplicationPort, ApprovalTaskQueryPort {
    private final ApprovalRoundMapper roundMapper;
    private final ApprovalActionMapper actionMapper;
    private final ApprovalSchemeService schemeService;
    private final TaskApprovalWorkflowPort workflowPort;
    private final TaskInstanceMapper taskMapper;
    private final TaskSubmissionMapper submissionMapper;
    private final TaskTemplateService templateService;
    private final TemplateFormRuntime formRuntime;
    private final TaskVisibilityService visibilityService;
    private final TaskDraftAttachmentService attachmentService;
    private final UserMapper userMapper;
    private final AuditLogMapper auditLogMapper;

    private final ApprovalRecords records;
    private final ApprovalViewAssembler views;
    private final ApprovalActionPolicy actionPolicy;
    private final ApprovalCompletionHandler completionHandler;

    /** 参数类型和顺序与拆分前 {@code @RequiredArgsConstructor} 生成的构造函数一致。 */
    public ApprovalRuntimeService(ApprovalRoundMapper roundMapper,
                                  ApprovalActionMapper actionMapper,
                                  ApprovalSchemeService schemeService,
                                  TaskApprovalWorkflowPort workflowPort,
                                  TaskInstanceMapper taskMapper,
                                  TaskSubmissionMapper submissionMapper,
                                  TaskSubmissionAttachmentMapper submissionAttachmentMapper,
                                  TaskDraftMapper draftMapper,
                                  TaskFieldFactMapper factMapper,
                                  TaskEventMapper eventMapper,
                                  TaskTemplateService templateService,
                                  TemplateFormRuntime formRuntime,
                                  TaskVisibilityService visibilityService,
                                  TaskDraftAttachmentService attachmentService,
                                  TaskNotificationOutbox notificationOutbox,
                                  TaskMetricService metricService,
                                  UserMapper userMapper,
                                  ObjectMapper objectMapper,
                                  AuditLogMapper auditLogMapper,
                                  ApplicationEventPublisher eventPublisher) {
        this.roundMapper = roundMapper;
        this.actionMapper = actionMapper;
        this.schemeService = schemeService;
        this.workflowPort = workflowPort;
        this.taskMapper = taskMapper;
        this.submissionMapper = submissionMapper;
        this.templateService = templateService;
        this.formRuntime = formRuntime;
        this.visibilityService = visibilityService;
        this.attachmentService = attachmentService;
        this.userMapper = userMapper;
        this.auditLogMapper = auditLogMapper;
        this.records = new ApprovalRecords(roundMapper, actionMapper, submissionMapper, taskMapper);
        this.views = new ApprovalViewAssembler(actionMapper, submissionAttachmentMapper, templateService, formRuntime);
        this.actionPolicy = new ApprovalActionPolicy(schemeService, objectMapper, submissionAttachmentMapper, views);
        this.completionHandler = new ApprovalCompletionHandler(roundMapper, submissionMapper, taskMapper,
            submissionAttachmentMapper, draftMapper, factMapper, eventMapper, metricService, attachmentService,
            notificationOutbox, eventPublisher, records);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Long start(TaskInstance task, TaskSubmission submission, Long submittedBy) {
        ApprovalSchemeVersion version = schemeService.requirePublishedVersion(
            task.getTenantId(), task.getApprovalSchemeVersionId());
        int roundNumber = Math.toIntExact(roundMapper.selectCount(new LambdaQueryWrapper<ApprovalRound>()
            .eq(ApprovalRound::getTenantId, task.getTenantId())
            .eq(ApprovalRound::getTaskId, task.getId()))) + 1;
        ApprovalRound round = new ApprovalRound();
        round.setTenantId(task.getTenantId());
        round.setTaskId(task.getId());
        round.setSubmissionId(submission.getId());
        round.setSchemeVersionId(version.getId());
        round.setRoundNumber(roundNumber);
        round.setProcessDefinitionId(version.getProcessDefinitionId());
        round.setStatus("pending");
        round.setStartedBy(submittedBy);
        round.setStartedAt(LocalDateTime.now());
        roundMapper.insert(round);

        var mapping = workflowPort.start(new ApprovalWorkflowStart(task.getTenantId(), submission.getId(),
            round.getId(), version.getProcessDefinitionId(), submittedBy));
        round.setProcessInstanceId(mapping.getProcessInstanceId());
        round.setStatus("in_review");
        roundMapper.updateById(round);
        return round.getId();
    }

    @Override
    public Long findRoundId(String tenantId, Long submissionId) {
        ApprovalRound round = roundMapper.selectOne(new LambdaQueryWrapper<ApprovalRound>()
            .eq(ApprovalRound::getTenantId, tenantId)
            .eq(ApprovalRound::getSubmissionId, submissionId)
            .orderByDesc(ApprovalRound::getRoundNumber).last("LIMIT 1"));
        return round == null ? null : round.getId();
    }

    @Override
    public PageResult<ApprovalTaskSummaryVO> pending(SecurityUser user, String keyword, Long templateId,
                                                      String status, String priority, Boolean overdue,
                                                      Long groupId, java.time.LocalDate from,
                                                      java.time.LocalDate to, int page, int size) {
        ApprovalAccess.requireApprovalRead(user);
        if (!ApprovalAccess.hasApprovalPermissions(user)) {
            return emptyPage(page, size);
        }
        List<ApprovalTaskSummaryVO> visible = workflowPort.listPending(user).stream()
            .map(workflowTask -> summary(user, workflowTask))
            .filter(java.util.Objects::nonNull)
            .filter(item -> !StringUtils.hasText(keyword)
                || item.title().toLowerCase().contains(keyword.trim().toLowerCase())
                || item.nodeName().toLowerCase().contains(keyword.trim().toLowerCase()))
            .filter(item -> !StringUtils.hasText(status) || "in_review".equals(status))
            .filter(item -> !StringUtils.hasText(priority) || priority.equals(item.priority()))
            .filter(item -> overdue == null || overdue.equals(item.overdue()))
            .filter(item -> from == null || item.businessDate() != null && !item.businessDate().isBefore(from))
            .filter(item -> to == null || item.businessDate() != null && !item.businessDate().isAfter(to))
            .filter(item -> matchesTaskFilters(user.getTenantId(), item.taskId(), templateId, groupId))
            .toList();
        int safePage = Math.max(1, page);
        int safeSize = Math.min(200, Math.max(1, size));
        int offset = Math.min((safePage - 1) * safeSize, visible.size());
        int end = Math.min(offset + safeSize, visible.size());
        PageResult<ApprovalTaskSummaryVO> result = new PageResult<>();
        result.setRecords(visible.subList(offset, end));
        result.setTotal(visible.size());
        result.setPage(safePage);
        result.setSize(safeSize);
        return result;
    }

    @Override
    public PageResult<ApprovalTaskSummaryVO> pending(SecurityUser user, String keyword, int page, int size) {
        return pending(user, keyword, null, null, null, null, null, null, null, page, size);
    }

    private boolean matchesTaskFilters(String tenantId, Long taskId, Long templateId, Long groupId) {
        if (templateId == null && groupId == null) return true;
        TaskInstance task = taskMapper.selectOne(new LambdaQueryWrapper<TaskInstance>()
            .eq(TaskInstance::getTenantId, tenantId).eq(TaskInstance::getId, taskId));
        if (task == null || groupId != null && !groupId.equals(task.getGroupId())) return false;
        if (templateId == null) return true;
        TaskTemplateVersionVO version = templateService.getVersion(tenantId, task.getTemplateVersionId());
        return templateId.equals(version.getTemplateId());
    }

    public ApprovalTaskDetailVO detail(SecurityUser user, String approvalTaskId) {
        ApprovalAccess.requireApprovalRead(user);
        ApprovalWorkflowTask workflowTask = workflowPort.requirePending(user, approvalTaskId);
        ApprovalRound round = records.requireCurrentRound(user.getTenantId(), workflowTask);
        TaskSubmission submission = records.requireSubmission(user.getTenantId(), workflowTask.submissionId());
        TaskInstance task = records.requireTask(user.getTenantId(), submission.getTaskId());
        ApprovalAccess.requireApprovalVisibility(task, user);
        TaskTemplateVersionVO template = templateService.getVersion(user.getTenantId(), task.getTemplateVersionId());
        List<TaskFieldDefinition> visibleFields = template.getFields().stream()
            .filter(field -> formRuntime.fieldVisibleForRole(field, "approver"))
            .toList();
        Set<String> visibleKeys = visibleFields.stream().map(TaskFieldDefinition::getKey)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
        return new ApprovalTaskDetailVO(views.summary(task, workflowTask), views.toVO(round, visibleKeys),
            submission.getVersion(),
            ApprovalViewAssembler.visibleValues(submission.getFormData(), visibleKeys),
            ApprovalViewAssembler.visibleValues(submission.getComputedValues(), visibleKeys),
            visibleFields, views.attachments(user.getTenantId(), submission.getId()).stream()
                .filter(attachment -> ApprovalViewAssembler.canViewAttachment(visibleFields, attachment.fieldKey()))
                .toList(),
            actionPolicy.allowedActions(round.getTenantId(), round.getSchemeVersionId(), workflowTask.nodeKey()));
    }

    public TaskDraftAttachmentService.SubmissionAttachmentContent downloadAttachment(
            SecurityUser user, String approvalTaskId, Long attachmentId) {
        ApprovalAccess.requireApprovalRead(user);
        ApprovalWorkflowTask workflowTask = workflowPort.requirePending(user, approvalTaskId);
        ApprovalRound round = records.requireCurrentRound(user.getTenantId(), workflowTask);
        TaskSubmission submission = records.requireSubmission(user.getTenantId(), workflowTask.submissionId());
        TaskInstance task = records.requireTask(user.getTenantId(), submission.getTaskId());
        ApprovalAccess.requireApprovalVisibility(task, user);
        var metadata = attachmentService.findSubmission(user.getTenantId(), round.getSubmissionId(), attachmentId);
        TaskTemplateVersionVO template = templateService.getVersion(user.getTenantId(), task.getTemplateVersionId());
        boolean visible = ApprovalViewAssembler.canViewAttachment(template.getFields().stream()
            .filter(field -> formRuntime.fieldVisibleForRole(field, "approver")).toList(), metadata.getFieldKey());
        if (!visible) throw BusinessException.forbidden("APPROVAL_ATTACHMENT_HIDDEN", "无权读取该附件");
        TaskDraftAttachmentService.SubmissionAttachmentContent content =
            attachmentService.downloadSubmission(user.getTenantId(), round.getSubmissionId(), attachmentId);
        if (Boolean.TRUE.equals(content.sensitive())) {
            auditLogMapper.insert(AuditLog.builder().tenantId(user.getTenantId()).module("approval")
                .action("attachment_download").targetId(attachmentId).targetType("task_submission_attachment")
                .operatorId(user.getUserId()).remark("审批人下载敏感任务附件").createdAt(LocalDateTime.now()).build());
        }
        return content;
    }

    @Transactional(rollbackFor = Exception.class)
    public ApprovalRoundVO act(SecurityUser user, String approvalTaskId, ApprovalActionRequest request) {
        ApprovalAccess.requireApprovalRead(user);
        String actionName = request.action();
        if (!ApprovalActionPolicy.ACTIONS.contains(actionName)) {
            throw BusinessException.badRequest("APPROVAL_ACTION_INVALID", "审批动作无效");
        }
        if (Set.of("return_for_changes", "return_previous_node", "terminate").contains(actionName)
                && !StringUtils.hasText(request.comment())) {
            throw BusinessException.badRequest("APPROVAL_COMMENT_REQUIRED", "退回或终止必须填写理由");
        }
        ApprovalWorkflowTask workflowTask = workflowPort.requirePending(user, approvalTaskId);
        ApprovalRound round = records.requireCurrentRound(user.getTenantId(), workflowTask);
        TaskSubmission submission = records.requireSubmission(user.getTenantId(), round.getSubmissionId());
        TaskInstance task = records.requireTask(user.getTenantId(), round.getTaskId());
        ApprovalAccess.requireApprovalVisibility(task, user);
        if (!actionPolicy.allowedActions(round.getTenantId(), round.getSchemeVersionId(), workflowTask.nodeKey())
                .contains(actionName)) {
            throw BusinessException.forbidden("APPROVAL_ACTION_NOT_ALLOWED", "当前审批方案不允许该动作");
        }
        actionPolicy.validateComments(task, submission, request);
        ApprovalAction action = actionPolicy.action(user, workflowTask, round, request);
        actionMapper.insert(action);
        Map<String, Object> variables = Map.of("approvalAction", actionName, "approvalActionId", action.getId());
        if ("return_previous_node".equals(actionName)) {
            workflowPort.returnToNode(user, workflowTask,
                actionPolicy.previousNode(round.getTenantId(), round.getSchemeVersionId(), workflowTask.nodeKey()),
                ApprovalActionPolicy.trimmed(request.comment()), variables);
        } else {
            workflowPort.complete(user, workflowTask, "approve".equals(actionName),
                ApprovalActionPolicy.trimmed(request.comment()), variables);
        }
        return views.toVO(records.requireRound(user.getTenantId(), round.getId()), views.visibleKeys(task, "approver"));
    }

    public List<ApprovalRoundVO> rounds(SecurityUser user, Long taskId) {
        TaskInstance task = records.requireTask(user.getTenantId(), taskId);
        visibilityService.requireView(task, user);
        Set<String> visibleKeys = views.visibleKeys(task, visibilityService.actions(task, user).canViewSensitive()
            ? "executor" : "copied");
        return roundMapper.selectList(new LambdaQueryWrapper<ApprovalRound>()
            .eq(ApprovalRound::getTenantId, user.getTenantId())
            .eq(ApprovalRound::getTaskId, taskId)
            .orderByDesc(ApprovalRound::getRoundNumber)).stream()
            .map(round -> views.toVO(round, visibleKeys)).toList();
    }

    public ApprovalRoundVO round(SecurityUser user, Long roundId) {
        ApprovalRound round = records.requireRound(user.getTenantId(), roundId);
        TaskInstance task = records.requireTask(user.getTenantId(), round.getTaskId());
        visibilityService.requireView(task, user);
        return views.toVO(round, views.visibleKeys(task, visibilityService.actions(task, user).canViewSensitive()
            ? "executor" : "copied"));
    }

    public boolean canApprove(String tenantId, Long submissionId, SecurityUser user) {
        if (!tenantId.equals(user.getTenantId()) || !ApprovalAccess.hasApprovalPermissions(user)) return false;
        TaskSubmission submission = submissionMapper.selectOne(new LambdaQueryWrapper<TaskSubmission>()
            .eq(TaskSubmission::getTenantId, tenantId).eq(TaskSubmission::getId, submissionId));
        if (submission == null) return false;
        TaskInstance task = taskMapper.selectOne(new LambdaQueryWrapper<TaskInstance>()
            .eq(TaskInstance::getTenantId, tenantId).eq(TaskInstance::getId, submission.getTaskId()));
        return task != null && task.getTenantId().equals(user.getTenantId());
    }

    public boolean canSubmit(String tenantId, Long submissionId, SecurityUser user) {
        if (!tenantId.equals(user.getTenantId())) return false;
        TaskSubmission submission = submissionMapper.selectOne(new LambdaQueryWrapper<TaskSubmission>()
            .eq(TaskSubmission::getTenantId, tenantId).eq(TaskSubmission::getId, submissionId));
        return submission != null && user.getUserId().equals(submission.getSubmittedBy());
    }

    public Map<String, String> summary(String tenantId, Long submissionId, SecurityUser viewer) {
        TaskSubmission submission = submissionMapper.selectOne(new LambdaQueryWrapper<TaskSubmission>()
            .eq(TaskSubmission::getTenantId, tenantId).eq(TaskSubmission::getId, submissionId));
        if (submission == null) return Map.of();
        TaskInstance task = taskMapper.selectOne(new LambdaQueryWrapper<TaskInstance>()
            .eq(TaskInstance::getTenantId, tenantId).eq(TaskInstance::getId, submission.getTaskId()));
        if (task == null || viewer == null || !task.getTenantId().equals(viewer.getTenantId())) return Map.of();
        User submitter = userMapper.selectById(submission.getSubmittedBy());
        return Map.of("title", task.getTitle(), "summary", "提交版本 V" + submission.getVersion(),
            "url", "/tasks/" + task.getId(), "submitter",
            submitter == null ? String.valueOf(submission.getSubmittedBy())
                : StringUtils.hasText(submitter.getRealName()) ? submitter.getRealName() : submitter.getUsername());
    }

    @Transactional(rollbackFor = Exception.class)
    public void onWorkflowCompleted(WorkflowCompletedEvent event) {
        completionHandler.handle(event);
    }

    private ApprovalTaskSummaryVO summary(SecurityUser user, ApprovalWorkflowTask workflowTask) {
        ApprovalRound round = roundMapper.selectOne(new LambdaQueryWrapper<ApprovalRound>()
            .eq(ApprovalRound::getTenantId, user.getTenantId()).eq(ApprovalRound::getId, workflowTask.roundId())
            .eq(ApprovalRound::getStatus, "in_review"));
        if (round == null) return null;
        TaskInstance task = taskMapper.selectOne(new LambdaQueryWrapper<TaskInstance>()
            .eq(TaskInstance::getTenantId, user.getTenantId()).eq(TaskInstance::getId, round.getTaskId()));
        if (task == null || !task.getTenantId().equals(user.getTenantId())) return null;
        return views.summary(task, workflowTask);
    }

    private PageResult<ApprovalTaskSummaryVO> emptyPage(int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(200, Math.max(1, size));
        PageResult<ApprovalTaskSummaryVO> result = new PageResult<>();
        result.setRecords(List.of());
        result.setTotal(0);
        result.setPage(safePage);
        result.setSize(safeSize);
        return result;
    }
}
