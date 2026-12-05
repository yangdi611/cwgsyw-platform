package com.cwgsyw.platform.module.workflow.participant;

import com.cwgsyw.platform.module.org.UserGroupMembershipMapper;
import com.cwgsyw.platform.module.workflow.template.TemplateApproverResolver;
import lombok.extern.slf4j.Slf4j;
import org.flowable.common.engine.api.delegate.event.FlowableEngineEventType;
import org.flowable.common.engine.api.delegate.event.FlowableEntityEvent;
import org.flowable.common.engine.api.delegate.event.FlowableEvent;
import org.flowable.common.engine.api.delegate.event.FlowableEventListener;
import org.flowable.identitylink.api.IdentityLinkType;
import org.flowable.identitylink.service.impl.persistence.entity.IdentityLinkEntity;
import org.flowable.task.service.impl.persistence.entity.TaskEntity;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 任务创建时把候选人记为单据的流程参与人：处理人、候选用户、候选组展开后的成员（{@code group_{id}} 取组成员，
 * {@code role_{code}} 取本租户有效持有该角色的用户）。
 *
 * <p>业务类型、业务 ID 和租户取自流程变量（统一运行时和任务审批两个启动入口都会写入）；缺少时跳过，
 * 例如手工发起的通用流程。记录失败只告警，不影响流程推进；查看单据时对运行中任务候选人的实时判断兜底。
 *
 * <p>依赖用 {@link Lazy} 注入：本监听器在流程引擎创建时注册，不能反过来依赖由引擎创建的 Bean。
 */
@Slf4j
@Component
public class ApprovalParticipantTaskListener implements FlowableEventListener {

    private final ApprovalParticipantService participantService;
    private final UserGroupMembershipMapper membershipMapper;

    public ApprovalParticipantTaskListener(@Lazy ApprovalParticipantService participantService,
                                           @Lazy UserGroupMembershipMapper membershipMapper) {
        this.participantService = participantService;
        this.membershipMapper = membershipMapper;
    }

    @Override
    public void onEvent(FlowableEvent event) {
        if (event == null || event.getType() != FlowableEngineEventType.TASK_CREATED) return;
        if (!(event instanceof FlowableEntityEvent entityEvent) || !(entityEvent.getEntity() instanceof TaskEntity task)) {
            return;
        }
        try {
            recordCandidates(task);
        } catch (RuntimeException exception) {
            log.warn("记录流程参与人失败 taskId={}: {}", task.getId(), exception.getMessage());
        }
    }

    void recordCandidates(TaskEntity task) {
        String tenantId = StringUtils.hasText(task.getTenantId()) ? task.getTenantId() : text(task.getVariable("tenantId"));
        String businessType = text(task.getVariable("businessType"));
        String businessId = text(task.getVariable("businessId"));
        if (!StringUtils.hasText(tenantId) || !StringUtils.hasText(businessType) || !StringUtils.hasText(businessId)) {
            return;
        }
        Set<Long> users = new LinkedHashSet<>();
        addUser(users, task.getAssignee());
        List<IdentityLinkEntity> links = task.getIdentityLinks();
        if (links != null) {
            for (IdentityLinkEntity link : links) {
                if (!IdentityLinkType.CANDIDATE.equals(link.getType())) continue;
                addUser(users, link.getUserId());
                addGroupMembers(users, tenantId, link.getGroupId());
            }
        }
        participantService.record(tenantId, businessType, businessId, users, ApprovalParticipantService.ROLE_CANDIDATE);
    }

    private void addGroupMembers(Set<Long> users, String tenantId, String token) {
        if (!StringUtils.hasText(token)) return;
        if (token.startsWith(TemplateApproverResolver.GROUP_PREFIX)) {
            Long groupId = number(token.substring(TemplateApproverResolver.GROUP_PREFIX.length()));
            if (groupId == null) return;
            List<Long> members = membershipMapper.findUserIdsByGroup(tenantId, groupId);
            if (members != null) users.addAll(members);
        } else if (token.startsWith(TemplateApproverResolver.ROLE_PREFIX)) {
            String roleCode = token.substring(TemplateApproverResolver.ROLE_PREFIX.length());
            users.addAll(participantService.userIdsWithRole(tenantId, roleCode));
        }
    }

    private static void addUser(Set<Long> users, String userId) {
        Long id = number(userId);
        if (id != null) users.add(id);
    }

    private static Long number(String value) {
        if (!StringUtils.hasText(value)) return null;
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    @Override
    public boolean isFailOnException() {
        return false;
    }

    @Override
    public boolean isFireOnTransactionLifecycleEvent() {
        return false;
    }

    @Override
    public String getOnTransaction() {
        return null;
    }
}
