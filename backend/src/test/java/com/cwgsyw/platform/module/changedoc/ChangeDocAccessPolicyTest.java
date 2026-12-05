package com.cwgsyw.platform.module.changedoc;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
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
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.flowable.task.api.Task;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ChangeDocAccessPolicyTest {
    @Mock ChangeDocMapper changeDocMapper;
    @Mock UserMapper userMapper;
    @Mock AuditLogMapper auditLogMapper;
    @Mock ApprovalIdentityService identityService;
    @Mock ApprovalParticipantService participantService;

    @InjectMocks ChangeDocAccessPolicy policy;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, ChangeDoc.class);
        TableInfoHelper.initTableInfo(assistant, User.class);
    }

    @Test
    void participantCanViewReadOnlyAndTheViewIsAudited() {
        SecurityUser participant = member(8L);
        when(changeDocMapper.selectById(90L)).thenReturn(doc(90L, "default", 1L));
        when(participantService.isParticipant("default", "change_doc", "90", 8L)).thenReturn(true);

        assertThat(policy.requireViewable(participant, 90L, true).getId()).isEqualTo(90L);

        ArgumentCaptor<AuditLog> audit = ArgumentCaptor.forClass(AuditLog.class);
        verify(auditLogMapper).insert(audit.capture());
        assertThat(audit.getValue()).extracting(AuditLog::getModule, AuditLog::getAction, AuditLog::getTargetId,
                AuditLog::getOperatorId, AuditLog::getTenantId)
            .containsExactly("change_doc", "view_as_participant", 90L, 8L, "default");
        // 参与人不满足编辑规则
        assertThatThrownBy(() -> policy.requireEditable(participant, 90L)).isInstanceOf(BusinessException.class);
    }

    @Test
    void participantKeepsReadOnlyAccessAfterTheApprovalHasEnded() {
        SecurityUser participant = member(8L);
        when(changeDocMapper.selectById(90L)).thenReturn(doc(90L, "default", 1L));
        when(participantService.isParticipant("default", "change_doc", "90", 8L)).thenReturn(true);

        assertThat(policy.requireViewable(participant, 90L, false)).isNotNull();
        // 审批已结束：不需要查询运行中任务
        verify(identityService, never()).candidateTasksForBusiness(any(), any(), any());
        verifyNoInteractions(auditLogMapper);
    }

    @Test
    void currentCandidateCanViewAndIsRecordedAsParticipant() {
        SecurityUser candidate = member(8L);
        when(changeDocMapper.selectById(90L)).thenReturn(doc(90L, "default", 1L));
        when(identityService.candidateTasksForBusiness(candidate, GroupScope.MEMBERSHIPS_AND_SCOPE, "change_doc:90"))
            .thenReturn(List.of(mock(Task.class)));

        assertThat(policy.requireViewable(candidate, 90L, true)).isNotNull();
        verify(participantService).record("default", "change_doc", "90", 8L, ApprovalParticipantService.ROLE_CANDIDATE);
        verify(auditLogMapper).insert(any(AuditLog.class));
    }

    @Test
    void sameGroupMemberWhoIsNeitherApplicantNorCandidateCannotSeeTheDoc() {
        SecurityUser member = member(9L);
        when(changeDocMapper.selectById(90L)).thenReturn(doc(90L, "default", 1L));
        when(identityService.candidateTasksForBusiness(member, GroupScope.MEMBERSHIPS_AND_SCOPE, "change_doc:90"))
            .thenReturn(List.of());

        assertThatThrownBy(() -> policy.requireViewable(member, 90L, true))
            .isInstanceOf(BusinessException.class)
            .satisfies(error -> assertThat(((BusinessException) error).getErrorCode()).isEqualTo("RESOURCE_NOT_FOUND"));
        verifyNoInteractions(auditLogMapper);
    }

    @Test
    void docOfAnotherTenantIsNotFoundEvenForParticipants() {
        when(changeDocMapper.selectById(90L)).thenReturn(doc(90L, "other-tenant", 1L));

        assertThatThrownBy(() -> policy.requireViewable(member(8L), 90L, true)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(participantService, identityService);
    }

    @Test
    void editRulesAreUnchangedAndNeverAudited() {
        when(changeDocMapper.selectById(90L)).thenReturn(doc(90L, "default", 8L));
        // 申请人本人
        assertThat(policy.requireEditable(member(8L), 90L)).isNotNull();
        assertThat(policy.requireViewable(member(8L), 90L, true)).isNotNull();
        // 管理员范围
        SecurityUser admin = new SecurityUser(2L, "admin", "", "default", null, "tenant", Set.of());
        assertThat(policy.requireEditable(admin, 90L)).isNotNull();
        // 申请人所在组的组长（含成员关系中的 leader）
        SecurityUser leader = member(5L);
        User applicant = new User();
        applicant.setTenantId("default");
        applicant.setGroupId(3L);
        when(changeDocMapper.selectById(91L)).thenReturn(doc(91L, "default", 4L));
        when(identityService.isGroupLeader("default", 5L, 3L)).thenReturn(true);
        when(userMapper.selectById(4L)).thenReturn(applicant);
        assertThat(policy.requireEditable(leader, 91L)).isNotNull();

        verifyNoInteractions(auditLogMapper, participantService);
    }

    @Test
    void listScopeAddsParticipatedAndCurrentlyApprovingDocs() {
        SecurityUser member = member(8L);
        when(participantService.businessIds("default", "change_doc", 8L)).thenReturn(List.of("90", "not-a-number"));
        when(identityService.candidateBusinessIds(member, GroupScope.MEMBERSHIPS_AND_SCOPE, "change_doc"))
            .thenReturn(List.of("91"));

        LambdaQueryWrapper<ChangeDoc> query = policy.applyListScope(new LambdaQueryWrapper<ChangeDoc>()
            .eq(ChangeDoc::getTenantId, "default"), member);

        String sql = query.getSqlSegment();
        assertThat(sql).contains("applicant_id").contains("OR").contains("id IN");
        assertThat(query.getParamNameValuePairs().values()).contains(8L, 90L, 91L);
    }

    @Test
    void listScopeForPlainMemberWithoutParticipationIsOwnDocsOnly() {
        SecurityUser member = member(8L);
        when(participantService.businessIds("default", "change_doc", 8L)).thenReturn(List.of());
        when(identityService.candidateBusinessIds(member, GroupScope.MEMBERSHIPS_AND_SCOPE, "change_doc"))
            .thenReturn(List.of());

        String sql = policy.applyListScope(new LambdaQueryWrapper<>(), member).getSqlSegment();
        assertThat(sql).contains("applicant_id").doesNotContain("OR");
    }

    private static SecurityUser member(Long userId) {
        return new SecurityUser(userId, "user-" + userId, "", "default", 3L, "group", Set.of("change_doc:read"));
    }

    private static ChangeDoc doc(Long id, String tenantId, Long applicantId) {
        ChangeDoc doc = new ChangeDoc();
        doc.setId(id);
        doc.setTenantId(tenantId);
        doc.setApplicantId(applicantId);
        doc.setStatus("pending");
        return doc;
    }
}
