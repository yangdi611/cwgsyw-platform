package com.cwgsyw.platform.module.approval.service;

import com.cwgsyw.platform.common.BusinessException;
import com.cwgsyw.platform.module.task.runtime.entity.TaskInstance;
import com.cwgsyw.platform.security.SecurityUser;

/**
 * 任务审批的权限前置检查。由 {@link ApprovalRuntimeService} 拆出，行为保持不变。
 */
final class ApprovalAccess {

    private ApprovalAccess() {
    }

    static void requireApprovalRead(SecurityUser user) {
        if (!user.getPermissions().contains("work_item:read")) {
            throw BusinessException.forbidden("WORK_ITEM_READ_DENIED", "缺少工作项读取权限");
        }
    }

    static void requireApprovalVisibility(TaskInstance task, SecurityUser user) {
        if (!hasApprovalPermissions(user)) {
            throw BusinessException.forbidden("APPROVAL_PERMISSION_DENIED", "缺少审批权限");
        }
        if (!task.getTenantId().equals(user.getTenantId())) {
            throw BusinessException.forbidden("APPROVAL_TASK_ACCESS_DENIED", "无权访问关联任务");
        }
    }

    static boolean hasApprovalPermissions(SecurityUser user) {
        return user.getPermissions().contains("workflow:approve")
            && user.getPermissions().contains("work_item:approve");
    }
}
