package com.cwgsyw.platform.module.changedoc;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.cwgsyw.platform.common.AuditLogMapper;
import com.cwgsyw.platform.common.BusinessException;
import com.cwgsyw.platform.common.entity.AuditLog;
import com.cwgsyw.platform.module.changedoc.entity.ChangeDoc;
import com.cwgsyw.platform.module.user.UserMapper;
import com.cwgsyw.platform.module.user.entity.User;
import com.cwgsyw.platform.module.workflow.identity.ApprovalIdentityService;
import com.cwgsyw.platform.module.workflow.identity.ApprovalIdentityService.GroupScope;
import com.cwgsyw.platform.module.workflow.participant.ApprovalParticipantService;
import com.cwgsyw.platform.security.SecurityUser;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 变更单的数据访问规则（YAN-132 从 {@link ChangeDocService} 拆出）。
 *
 * <ul>
 *   <li><b>编辑规则</b>：管理员范围（tenant / platform）、申请人本人、申请人所在组的组长。
 *       用于编辑、提交、审批、删除等所有写入或流转操作。</li>
 *   <li><b>查看规则</b>：编辑规则，<b>或</b>该单据的流程参与人，<b>或</b>该单据运行中审批任务的候选人。
 *       参与人只能只读查看，仅凭参与人身份查看时写审计 {@code view_as_participant}。</li>
 * </ul>
 * 不满足时一律按“不存在”处理，不暴露单据是否存在。
 */
@Component
@RequiredArgsConstructor
public class ChangeDocAccessPolicy {

    static final String BUSINESS_TYPE = "change_doc";
    static final String VIEW_AS_PARTICIPANT = "view_as_participant";

    private final ChangeDocMapper changeDocMapper;
    private final UserMapper userMapper;
    private final AuditLogMapper auditLogMapper;
    private final ApprovalIdentityService identityService;
    private final ApprovalParticipantService participantService;

    /** 写入或流转前调用：只按编辑规则放行，参与人不能通过。 */
    public ChangeDoc requireEditable(SecurityUser user, Long id) {
        ChangeDoc doc = loadInTenant(user, id);
        if (!canEdit(user, doc)) throw notFound();
        return doc;
    }

    /**
     * 只读查看前调用：编辑规则，或参与人，或运行中任务的候选人。
     *
     * @param auditParticipantView 仅凭参与身份放行时是否写审计；查看单据详情时写，子资源（快照、CI 关联）不重复写
     */
    public ChangeDoc requireViewable(SecurityUser user, Long id, boolean auditParticipantView) {
        ChangeDoc doc = loadInTenant(user, id);
        if (canEdit(user, doc)) return doc;
        String businessId = String.valueOf(doc.getId());
        boolean participant = participantService.isParticipant(user.getTenantId(), BUSINESS_TYPE, businessId,
            user.getUserId());
        if (!participant && isCurrentCandidate(user, businessId)) {
            // 本次上线前已经创建的任务没有候选人记录，查看时补记
            participantService.record(user.getTenantId(), BUSINESS_TYPE, businessId, user.getUserId(),
                ApprovalParticipantService.ROLE_CANDIDATE);
            participant = true;
        }
        if (!participant) throw notFound();
        if (auditParticipantView) auditParticipantView(user, doc);
        return doc;
    }

    /** 按 ID 判断是否满足编辑规则；单据不存在或不在本租户时为 false。 */
    public boolean canEdit(SecurityUser user, Long id) {
        ChangeDoc doc = id == null ? null : changeDocMapper.selectById(id);
        return doc != null && user.getTenantId().equals(doc.getTenantId()) && canEdit(user, doc);
    }

    /** 编辑规则：管理员范围、申请人本人、申请人所在组的组长（含成员关系中的 leader）。 */
    public boolean canEdit(SecurityUser user, ChangeDoc doc) {
        if (isAdminScope(user)) return true;
        if (doc.getApplicantId() == null) return false;
        if (doc.getApplicantId().equals(user.getUserId())) return true;
        if (!isGroupLeader(user)) return false;
        User applicant = userMapper.selectById(doc.getApplicantId());
        return applicant != null && user.getTenantId().equals(applicant.getTenantId())
            && user.getGroupId().equals(applicant.getGroupId());
    }

    /** 列表范围：编辑规则可见的单据，加上参与过的单据和正在审批的单据。 */
    public LambdaQueryWrapper<ChangeDoc> applyListScope(LambdaQueryWrapper<ChangeDoc> query, SecurityUser user) {
        if (isAdminScope(user)) return query;
        List<Long> groupMemberIds = isGroupLeader(user) ? groupMemberIds(user) : null;
        Set<Long> participated = participatedDocIds(user);
        return query.and(scope -> {
            if (groupMemberIds == null) {
                scope.eq(ChangeDoc::getApplicantId, user.getUserId());
            } else if (groupMemberIds.isEmpty()) {
                scope.apply("1 = 0");
            } else {
                scope.in(ChangeDoc::getApplicantId, groupMemberIds);
            }
            if (!participated.isEmpty()) scope.or().in(ChangeDoc::getId, participated);
        });
    }

    private Set<Long> participatedDocIds(SecurityUser user) {
        Set<Long> ids = new LinkedHashSet<>();
        participantService.businessIds(user.getTenantId(), BUSINESS_TYPE, user.getUserId())
            .forEach(id -> addId(ids, id));
        identityService.candidateBusinessIds(user, GroupScope.MEMBERSHIPS_AND_SCOPE, BUSINESS_TYPE)
            .forEach(id -> addId(ids, id));
        return ids;
    }

    private boolean isCurrentCandidate(SecurityUser user, String businessId) {
        return !identityService.candidateTasksForBusiness(user, GroupScope.MEMBERSHIPS_AND_SCOPE,
            BUSINESS_TYPE + ':' + businessId).isEmpty();
    }

    private void auditParticipantView(SecurityUser user, ChangeDoc doc) {
        auditLogMapper.insert(AuditLog.builder()
            .tenantId(user.getTenantId()).module(BUSINESS_TYPE).action(VIEW_AS_PARTICIPANT)
            .targetId(doc.getId()).targetType("ChangeDoc").operatorId(user.getUserId())
            .remark("以流程参与人身份只读查看")
            .createdAt(LocalDateTime.now()).build());
    }

    private List<Long> groupMemberIds(SecurityUser user) {
        return userMapper.selectList(new LambdaQueryWrapper<User>()
                .eq(User::getTenantId, user.getTenantId())
                .eq(User::getGroupId, user.getGroupId()))
            .stream().map(User::getId).toList();
    }

    private ChangeDoc loadInTenant(SecurityUser user, Long id) {
        ChangeDoc doc = id == null ? null : changeDocMapper.selectById(id);
        if (doc == null || !user.getTenantId().equals(doc.getTenantId())) throw notFound();
        return doc;
    }

    private boolean isGroupLeader(SecurityUser user) {
        if (!"group".equals(user.getGroupScope()) || user.getGroupId() == null) return false;
        return identityService.isGroupLeader(user.getTenantId(), user.getUserId(), user.getGroupId());
    }

    private static boolean isAdminScope(SecurityUser user) {
        return "tenant".equals(user.getGroupScope()) || "platform".equals(user.getGroupScope());
    }

    private static void addId(Set<Long> ids, String value) {
        try {
            if (value != null) ids.add(Long.valueOf(value.trim()));
        } catch (NumberFormatException ignored) {
            // 非数字的业务 ID 不属于变更单
        }
    }

    private static BusinessException notFound() {
        return new BusinessException(404, "RESOURCE_NOT_FOUND", "变更文档不存在");
    }
}
