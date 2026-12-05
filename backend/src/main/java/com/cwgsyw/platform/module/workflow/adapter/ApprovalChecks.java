package com.cwgsyw.platform.module.workflow.adapter;

import com.cwgsyw.platform.security.SecurityUser;
import org.springframework.util.StringUtils;

/** 业务适配器共用的审批前置校验（YAN-132）。 */
final class ApprovalChecks {

    private ApprovalChecks() {
    }

    /** 用户存在，且单据所在租户就是用户所在租户。 */
    static boolean sameTenant(String tenantId, SecurityUser user) {
        return user != null && StringUtils.hasText(tenantId) && tenantId.equals(user.getTenantId());
    }

    /** 可选的附加审批权限：未配置时不要求；配置后用户必须持有。 */
    static boolean hasExtraPermission(SecurityUser user, String permission) {
        if (!StringUtils.hasText(permission)) return true;
        return user.getPermissions() != null && user.getPermissions().contains(permission.trim());
    }
}
