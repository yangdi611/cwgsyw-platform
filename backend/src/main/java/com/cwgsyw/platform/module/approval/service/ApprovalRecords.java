package com.cwgsyw.platform.module.approval.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.cwgsyw.platform.common.BusinessException;
import com.cwgsyw.platform.module.approval.entity.ApprovalAction;
import com.cwgsyw.platform.module.approval.entity.ApprovalRound;
import com.cwgsyw.platform.module.approval.mapper.ApprovalActionMapper;
import com.cwgsyw.platform.module.approval.mapper.ApprovalRoundMapper;
import com.cwgsyw.platform.module.approval.workflow.ApprovalWorkflowTask;
import com.cwgsyw.platform.module.task.runtime.entity.TaskInstance;
import com.cwgsyw.platform.module.task.runtime.entity.TaskSubmission;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskInstanceMapper;
import com.cwgsyw.platform.module.task.runtime.mapper.TaskSubmissionMapper;
import org.springframework.http.HttpStatus;

/**
 * 审批轮次、审批动作、任务提交和任务的按租户查询。由 {@link ApprovalRuntimeService} 拆出，行为保持不变。
 */
final class ApprovalRecords {
    private final ApprovalRoundMapper roundMapper;
    private final ApprovalActionMapper actionMapper;
    private final TaskSubmissionMapper submissionMapper;
    private final TaskInstanceMapper taskMapper;

    ApprovalRecords(ApprovalRoundMapper roundMapper, ApprovalActionMapper actionMapper,
                    TaskSubmissionMapper submissionMapper, TaskInstanceMapper taskMapper) {
        this.roundMapper = roundMapper;
        this.actionMapper = actionMapper;
        this.submissionMapper = submissionMapper;
        this.taskMapper = taskMapper;
    }

    ApprovalRound requireCurrentRound(String tenantId, ApprovalWorkflowTask workflowTask) {
        ApprovalRound round = requireRound(tenantId, workflowTask.roundId());
        if (!round.getSubmissionId().equals(workflowTask.submissionId())
                || !"in_review".equals(round.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "APPROVAL_ROUND_NOT_CURRENT", "审批轮次已结束或不匹配");
        }
        return round;
    }

    ApprovalRound requireRound(String tenantId, Long roundId) {
        ApprovalRound round = roundMapper.selectOne(new LambdaQueryWrapper<ApprovalRound>()
            .eq(ApprovalRound::getTenantId, tenantId).eq(ApprovalRound::getId, roundId));
        if (round == null) throw new BusinessException(HttpStatus.NOT_FOUND, "APPROVAL_ROUND_NOT_FOUND", "审批轮次不存在");
        return round;
    }

    TaskSubmission requireSubmission(String tenantId, Long submissionId) {
        TaskSubmission submission = submissionMapper.selectOne(new LambdaQueryWrapper<TaskSubmission>()
            .eq(TaskSubmission::getTenantId, tenantId).eq(TaskSubmission::getId, submissionId));
        if (submission == null) throw new BusinessException(HttpStatus.NOT_FOUND, "TASK_SUBMISSION_NOT_FOUND", "任务提交不存在");
        return submission;
    }

    TaskInstance requireTask(String tenantId, Long taskId) {
        TaskInstance task = taskMapper.selectOne(new LambdaQueryWrapper<TaskInstance>()
            .eq(TaskInstance::getTenantId, tenantId).eq(TaskInstance::getId, taskId));
        if (task == null) throw new BusinessException(HttpStatus.NOT_FOUND, "TASK_NOT_FOUND", "任务不存在");
        return task;
    }

    ApprovalAction latestAction(String tenantId, Long roundId) {
        return actionMapper.selectOne(new LambdaQueryWrapper<ApprovalAction>()
            .eq(ApprovalAction::getTenantId, tenantId).eq(ApprovalAction::getRoundId, roundId)
            .orderByDesc(ApprovalAction::getCreatedAt).orderByDesc(ApprovalAction::getId).last("LIMIT 1"));
    }

    Long latestApprover(ApprovalRound round) {
        ApprovalAction latest = latestAction(round.getTenantId(), round.getId());
        return latest == null ? round.getStartedBy() : latest.getApproverId();
    }
}
