package com.cwgsyw.platform.module.workflow.identity;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.cwgsyw.platform.module.org.GroupMapper;
import com.cwgsyw.platform.module.org.UserGroupMembershipMapper;
import com.cwgsyw.platform.module.org.entity.Group;
import com.cwgsyw.platform.module.org.entity.UserGroupMembership;
import com.cwgsyw.platform.module.rbac.RbacService;
import com.cwgsyw.platform.module.rbac.SysRoleMapper;
import com.cwgsyw.platform.module.rbac.entity.SysRole;
import com.cwgsyw.platform.module.user.UserMapper;
import com.cwgsyw.platform.module.user.entity.User;
import com.cwgsyw.platform.module.workflow.event.WorkflowBusinessInstance;
import com.cwgsyw.platform.module.workflow.event.WorkflowBusinessInstanceMapper;
import com.cwgsyw.platform.module.workflow.identity.ApprovalIdentityService.GroupScope;
import com.cwgsyw.platform.security.SecurityUser;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ApprovalIdentityServiceTest {
    @Mock TaskService taskService;
    @Mock WorkflowBusinessInstanceMapper businessInstanceMapper;
    @Mock UserGroupMembershipMapper membershipMapper;
    @Mock GroupMapper groupMapper;
    @Mock UserMapper userMapper;
    @Mock RbacService rbacService;
    @Mock SysRoleMapper roleMapper;

    @InjectMocks ApprovalIdentityService service;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, UserGroupMembership.class);
        TableInfoHelper.initTableInfo(assistant, WorkflowBusinessInstance.class);
        TableInfoHelper.initTableInfo(assistant, Group.class);
    }

    @Test
    void tokensCoverEveryMembershipThePrimaryGroupAndOnlyThisTenantsLiveRoles() {
        activeUser(7L, "tenant-a");
        when(membershipMapper.findEffectiveActiveBusinessGroupIds("tenant-a", 7L)).thenReturn(List.of(11L, 12L));
        when(rbacService.getUserRoleIds(7L)).thenReturn(List.of(1L, 2L, 3L));
        when(roleMapper.selectBatchIds(List.of(1L, 2L, 3L))).thenReturn(List.of(
            role("tenant-a", "auditor", false),
            role("tenant-b", "operator", false),
            role("tenant-a", "retired", true)));

        assertThat(service.candidateGroupTokens(user(7L, 13L, "tenant-a", "group"), GroupScope.MEMBERSHIPS))
            .containsExactly("group_11", "group_12", "group_13", "role_auditor");
    }

    @Test
    void tenantScopedUserGetsEveryTenantGroupOnlyWhenScopeExpansionIsRequested() {
        activeUser(7L, "tenant-a");
        when(membershipMapper.findEffectiveActiveBusinessGroupIds("tenant-a", 7L)).thenReturn(List.of());
        Group other = new Group();
        other.setId(40L);
        when(groupMapper.selectList(any())).thenReturn(List.of(other));

        SecurityUser admin = user(7L, null, "tenant-a", "tenant");
        assertThat(service.candidateGroupTokens(admin, GroupScope.MEMBERSHIPS_AND_SCOPE)).containsExactly("group_40");
        assertThat(service.candidateGroupTokens(admin, GroupScope.MEMBERSHIPS)).isEmpty();

        activeUser(8L, "tenant-a");
        when(membershipMapper.findEffectiveActiveBusinessGroupIds("tenant-a", 8L)).thenReturn(List.of());
        assertThat(service.candidateGroupTokens(user(8L, null, "tenant-a", "platform"),
            GroupScope.MEMBERSHIPS_AND_SCOPE)).containsExactly("group_40");
    }

    @Test
    void disabledDeletedOrForeignAccountsHaveNoCandidateIdentity() {
        User disabled = user(7L, "tenant-a", 0);
        when(userMapper.selectById(7L)).thenReturn(disabled);
        assertThat(service.candidateGroupTokens(user(7L, 13L, "tenant-a", "group"), GroupScope.MEMBERSHIPS)).isEmpty();

        User deleted = user(8L, "tenant-a", 1);
        deleted.setIsDeleted(true);
        when(userMapper.selectById(8L)).thenReturn(deleted);
        assertThat(service.isActiveUser("tenant-a", 8L)).isFalse();

        when(userMapper.selectById(9L)).thenReturn(user(9L, "tenant-b", 1));
        assertThat(service.isActiveUser("tenant-a", 9L)).isFalse();
        verifyNoInteractions(membershipMapper, rbacService);
    }

    @Test
    void everyLeaderOfAGroupIsRecognised() {
        activeUser(7L, "tenant-a");
        activeUser(8L, "tenant-a");
        activeUser(9L, "tenant-a");
        Group group = new Group();
        group.setId(20L);
        group.setLeaderId(7L);
        when(groupMapper.findByTenantAndIdIncludingDeleted("tenant-a", 20L)).thenReturn(group);
        // 8 号在成员关系里是 leader，9 号是普通成员
        when(membershipMapper.selectCount(any())).thenReturn(1L, 0L);

        assertThat(service.isGroupLeader("tenant-a", 7L, 20L)).isTrue();
        assertThat(service.isGroupLeader("tenant-a", 8L, 20L)).isTrue();
        assertThat(service.isGroupLeader("tenant-a", 9L, 20L)).isFalse();
    }

    @Test
    void disabledLeaderIsNotALeader() {
        when(userMapper.selectById(7L)).thenReturn(user(7L, "tenant-a", 0));
        assertThat(service.isGroupLeader("tenant-a", 7L, 20L)).isFalse();
        verify(groupMapper, never()).findByTenantAndIdIncludingDeleted(any(), any());
    }

    @Test
    void tasksAreAttributedByTheirOwnTenantThenByTheBusinessMappingAndOtherwiseHidden() {
        Task own = task("t1", "tenant-a", "p1");
        Task foreign = task("t2", "tenant-b", "p2");
        Task legacyMapped = task("t3", "", "p3");
        Task legacyUnknown = task("t4", null, "p4");
        WorkflowBusinessInstance mapping = new WorkflowBusinessInstance();
        mapping.setProcessInstanceId("p3");
        when(businessInstanceMapper.selectList(any())).thenReturn(List.of(mapping));

        assertThat(service.visibleInTenant("tenant-a", List.of(own, foreign, legacyMapped, legacyUnknown)))
            .containsExactly(own, legacyMapped);
    }

    @Test
    void assigneeOfAnotherTenantsTaskIsNotACandidate() {
        Task foreign = task("t2", "tenant-b", "p2");
        assertThat(service.isCandidate(foreign, user(7L, null, "tenant-a", "group"), GroupScope.MEMBERSHIPS)).isFalse();
        verifyNoInteractions(taskService, userMapper);
    }

    @Test
    void activeAssigneeInTheSameTenantIsACandidate() {
        activeUser(7L, "tenant-a");
        Task own = task("t1", "tenant-a", "p1");
        when(own.getAssignee()).thenReturn("7");
        assertThat(service.isCandidate(own, user(7L, null, "tenant-a", "group"), GroupScope.MEMBERSHIPS)).isTrue();
        verifyNoInteractions(taskService);
    }

    private void activeUser(Long id, String tenantId) {
        when(userMapper.selectById(id)).thenReturn(user(id, tenantId, 1));
    }

    private static User user(Long id, String tenantId, int status) {
        User user = new User();
        user.setId(id);
        user.setTenantId(tenantId);
        user.setStatus(status);
        return user;
    }

    private static SecurityUser user(Long id, Long groupId, String tenantId, String groupScope) {
        return new SecurityUser(id, "user-" + id, "", tenantId, groupId, groupScope, Set.of());
    }

    private static SysRole role(String tenantId, String code, boolean deleted) {
        SysRole role = new SysRole();
        role.setTenantId(tenantId);
        role.setCode(code);
        role.setIsDeleted(deleted);
        return role;
    }

    private static Task task(String id, String tenantId, String processInstanceId) {
        Task task = mock(Task.class);
        org.mockito.Mockito.lenient().when(task.getId()).thenReturn(id);
        org.mockito.Mockito.lenient().when(task.getTenantId()).thenReturn(tenantId);
        org.mockito.Mockito.lenient().when(task.getProcessInstanceId()).thenReturn(processInstanceId);
        return task;
    }
}
