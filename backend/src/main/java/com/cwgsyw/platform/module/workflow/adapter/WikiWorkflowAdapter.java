package com.cwgsyw.platform.module.workflow.adapter;

import com.cwgsyw.platform.common.AuditLogMapper;
import com.cwgsyw.platform.common.entity.AuditLog;
import com.cwgsyw.platform.common.AuditRemark;
import com.cwgsyw.platform.module.notification.NotificationService;
import com.cwgsyw.platform.module.user.UserMapper;
import com.cwgsyw.platform.module.user.entity.User;
import com.cwgsyw.platform.module.wiki.WikiPageMapper;
import com.cwgsyw.platform.module.wiki.entity.WikiPage;
import com.cwgsyw.platform.module.workflow.event.WorkflowCompletedEvent;
import com.cwgsyw.platform.security.SecurityUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * Wiki 页面发布审批适配器。
 *
 * <p>businessType = {@code wiki_page}，businessKey = {@code wiki_page:{pageId}}。
 * 直接操作 mapper 完成状态回写，避免与 WorkflowRuntimeFacade 形成 bean 循环。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WikiWorkflowAdapter implements BusinessWorkflowAdapter {

    public static final String BUSINESS_TYPE = "wiki_page";
    private static final String REVIEW_STATUS = "review";

    private final WikiPageMapper pageMapper;
    private final UserMapper userMapper;
    private final NotificationService notificationService;
    private final AuditLogMapper auditLogMapper;

    /** 流程审批的附加权限，默认不要求：是否能审批由流程候选人决定（YAN-132）。配置为 wiki:publish 可恢复旧规则。 */
    @Value("${approval.extra-permission.wiki:}")
    private String extraApprovePermission;

    @Override
    public String businessType() {
        return BUSINESS_TYPE;
    }

    @Override
    public String buildBusinessKey(String businessId) {
        return BUSINESS_TYPE + ":" + businessId;
    }

    @Override
    public Map<String, Object> buildStartVariables(BusinessWorkflowContext context) {
        Map<String, Object> vars = new HashMap<>();
        vars.put("pageId", context.getBusinessId());
        return vars;
    }

    @Override
    public BusinessWorkflowSummary buildSummary(String tenantId, String businessId, SecurityUser viewer) {
        WikiPage page = ApprovalChecks.sameTenant(tenantId, viewer) ? findInTenant(tenantId, businessId) : null;
        if (page == null) {
            return BusinessWorkflowSummary.builder().available(false).build();
        }
        String submitterName = null;
        if (page.getUpdatedBy() != null) {
            User u = userMapper.selectById(page.getUpdatedBy());
            if (u != null) submitterName = u.getRealName() != null ? u.getRealName() : u.getUsername();
        }
        return BusinessWorkflowSummary.builder()
            .available(true)
            .businessType(BUSINESS_TYPE)
            .businessId(businessId)
            .businessTitle(page.getTitle())
            .businessSummary("Wiki 页面发布审批：" + page.getTitle())
            .businessUrl("/wiki/" + page.getSpaceId() + "/" + page.getId())
            .submitterName(submitterName)
            .build();
    }

    @Override
    public boolean canApprove(String tenantId, String businessId, SecurityUser user) {
        // 候选人由流程运行时校验；这里只确认页面属于用户租户、处于审核中，以及可选的附加权限
        if (!ApprovalChecks.sameTenant(tenantId, user)) return false;
        if (!ApprovalChecks.hasExtraPermission(user, extraApprovePermission)) return false;
        WikiPage page = findInTenant(tenantId, businessId);
        return page != null && REVIEW_STATUS.equals(page.getStatus());
    }

    private WikiPage findInTenant(String tenantId, String businessId) {
        Long pageId;
        try {
            pageId = Long.valueOf(businessId);
        } catch (NumberFormatException exception) {
            return null;
        }
        WikiPage page = pageMapper.selectById(pageId);
        if (page == null || Boolean.TRUE.equals(page.getIsDeleted()) || !tenantId.equals(page.getTenantId())) {
            return null;
        }
        return page;
    }

    @Override
    public boolean canSubmit(String tenantId, String businessId, SecurityUser user) {
        WikiPage page = ApprovalChecks.sameTenant(tenantId, user) ? findInTenant(tenantId, businessId) : null;
        if (page == null) return false;
        return user != null && user.getPermissions() != null
            && user.getPermissions().contains("wiki:update");
    }

    @Override
    @Transactional
    public void onWorkflowCompleted(WorkflowCompletedEvent event) {
        Long pageId = Long.valueOf(event.getBusinessId());
        WikiPage page = pageMapper.selectById(pageId);
        if (page == null) {
            log.warn("Wiki 审批回调但页面不存在: pageId={}", pageId);
            return;
        }
        boolean approved = event.isApproved();
        page.setStatus(approved ? "published" : "draft");
        page.setProcessInstanceId(null);
        page.setUpdatedAt(LocalDateTime.now());
        pageMapper.updateById(page);

        auditLogMapper.insert(AuditLog.builder()
            .tenantId(page.getTenantId())
            .module("wiki")
            .action(approved ? "approve" : "reject")
            .targetId(pageId)
            .targetType("wiki_page")
            .operatorId(event.getApproverId() != null ? event.getApproverId() : 0L)
            .remark(AuditRemark.bounded(event.getComment()))
            .createdAt(LocalDateTime.now())
            .build());

        String title = approved ? "Wiki 审批通过" : "Wiki 审批被拒绝";
        String body = approved
            ? "《" + page.getTitle() + "》已审批通过并发布。"
            : "《" + page.getTitle() + "》审批被拒绝：" + (event.getComment() != null ? event.getComment() : "");
        notificationService.notify(page.getTenantId(), page.getCreatedBy(),
            title, body, "wiki_publish_approval", "wiki_page", pageId);
    }
}
