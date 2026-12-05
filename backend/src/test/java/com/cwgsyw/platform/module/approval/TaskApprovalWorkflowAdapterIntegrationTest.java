package com.cwgsyw.platform.module.approval;

import com.cwgsyw.platform.common.BusinessException;
import com.cwgsyw.platform.module.approval.workflow.ApprovalProcessNode;
import com.cwgsyw.platform.module.approval.workflow.ApprovalWorkflowStart;
import com.cwgsyw.platform.module.approval.workflow.ApprovalWorkflowTask;
import com.cwgsyw.platform.module.org.UserGroupMembershipMapper;
import com.cwgsyw.platform.module.rbac.RbacService;
import com.cwgsyw.platform.module.rbac.SysRoleMapper;
import com.cwgsyw.platform.module.rbac.entity.SysRole;
import com.cwgsyw.platform.module.user.UserMapper;
import com.cwgsyw.platform.module.user.entity.User;
import com.cwgsyw.platform.module.workflow.adapter.TaskApprovalWorkflowAdapter;
import com.cwgsyw.platform.module.workflow.event.WorkflowBusinessInstance;
import com.cwgsyw.platform.module.workflow.event.WorkflowBusinessInstanceMapper;
import com.cwgsyw.platform.module.workflow.identity.ApprovalIdentityService;
import com.cwgsyw.platform.module.workflow.participant.ApprovalParticipant;
import com.cwgsyw.platform.module.workflow.participant.ApprovalParticipantMapper;
import com.cwgsyw.platform.module.workflow.participant.ApprovalParticipantService;
import com.cwgsyw.platform.module.workflow.participant.ApprovalParticipantTaskListener;
import org.flowable.common.engine.api.delegate.event.FlowableEngineEventType;
import org.flowable.engine.impl.cfg.ProcessEngineConfigurationImpl;
import com.cwgsyw.platform.security.SecurityUser;
import com.cwgsyw.platform.support.OceanBaseTestSupport;
import org.flowable.engine.ProcessEngine;
import org.flowable.engine.ProcessEngineConfiguration;
import org.flowable.engine.delegate.ExecutionListener;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskApprovalWorkflowAdapterIntegrationTest {
    private static String dbName;
    private static ProcessEngine processEngine;
    private static final Long TENANT_B_USER = 901L;
    /** 参与人记录：mapper 桩把每次插入收集到这里（selectList 返回空，所以每次记录都会插入一行）。 */
    private static final List<ApprovalParticipant> RECORDED = new CopyOnWriteArrayList<>();
    private static final Map<Long, List<Long>> GROUP_MEMBERS = Map.of(
        9L, List.of(303L, 304L), 11L, List.of(305L), 12L, List.of(305L, 306L));
    private static final ApprovalParticipantService PARTICIPANTS = participantService();

    @BeforeAll
    static void startEngine() {
        // 参与人服务用 MyBatis-Plus 的 lambda 条件构造查询，测试中没有 MyBatis 上下文，需要先登记实体元数据
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(
                new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""), ApprovalParticipant.class);
        dbName = OceanBaseTestSupport.createAndMigrateDatabase("it_flowable8");
        ExecutionListener completionListener = execution -> { };
        ProcessEngineConfiguration configuration =
            ProcessEngineConfiguration.createStandaloneProcessEngineConfiguration();
        configuration.setJdbcUrl(OceanBaseTestSupport.jdbcUrl(dbName));
        configuration.setJdbcUsername(OceanBaseTestSupport.user());
        configuration.setJdbcPassword(OceanBaseTestSupport.password());
        configuration.setJdbcDriver("com.mysql.cj.jdbc.Driver");
        configuration.setDatabaseSchemaUpdate(ProcessEngineConfiguration.DB_SCHEMA_UPDATE_TRUE);
        configuration.setAsyncExecutorActivate(false);
        configuration.setBeans(Map.of("workflowCompletionListener", completionListener));
        // 与生产相同的任务创建监听：把候选人记为流程参与人
        UserGroupMembershipMapper members = proxy(UserGroupMembershipMapper.class, (method, args) -> {
            if ("findUserIdsByGroup".equals(method)) return GROUP_MEMBERS.getOrDefault((Long) args[1], List.of());
            return defaultValue(methodReturnType(method, UserGroupMembershipMapper.class));
        });
        ((ProcessEngineConfigurationImpl) configuration).setTypedEventListeners(Map.of(
            FlowableEngineEventType.TASK_CREATED.name(),
            List.of(new ApprovalParticipantTaskListener(PARTICIPANTS, members))));
        processEngine = configuration.buildProcessEngine();
    }

    @AfterAll
    static void stopEngine() {
        if (processEngine != null) processEngine.close();
        OceanBaseTestSupport.dropDatabaseQuietly(dbName);
    }

    @Test
    void specifiedUsersCanApproveReturnToPreviousNodeAndFinish() {
        Fixture fixture = fixture(List.of(), List.of());
        var deployment = fixture.adapter.publish("tenant-a", "task_approval_two_level", "两级审批", List.of(
            new ApprovalProcessNode("first_review", "一级审批", "101", null),
            new ApprovalProcessNode("second_review", "二级审批", "202", null)
        ));
        var mapping = fixture.adapter.start(new ApprovalWorkflowStart(
            "tenant-a", 501L, 601L, deployment.processDefinitionId(), 99L));

        var firstTask = processEngine.getTaskService().createTaskQuery()
            .processInstanceId(mapping.getProcessInstanceId()).singleResult();
        assertThat(firstTask.getTaskDefinitionKey()).isEqualTo("first_review");
        assertThat(firstTask.getAssignee()).isEqualTo("101");
        assertThat(recorded("tenant-a", "501", 101L, "candidate")).isTrue();
        assertThatThrownBy(() -> fixture.adapter.requirePending(user(202L, null), firstTask.getId()))
            .isInstanceOf(BusinessException.class)
            .satisfies(error -> assertThat(((BusinessException) error).getErrorCode())
                .isEqualTo("APPROVAL_NOT_CANDIDATE"));

        var first = fixture.adapter.requirePending(user(101L, null), firstTask.getId());
        fixture.adapter.complete(user(101L, null), first, true, "一级通过", Map.of());
        assertThat(recorded("tenant-a", "501", 101L, "approver")).isTrue();
        assertThat(recorded("tenant-a", "501", 202L, "candidate")).isTrue();
        var secondTask = processEngine.getTaskService().createTaskQuery()
            .processInstanceId(mapping.getProcessInstanceId()).singleResult();
        assertThat(secondTask.getTaskDefinitionKey()).isEqualTo("second_review");
        assertThat(secondTask.getAssignee()).isEqualTo("202");

        var second = fixture.adapter.requirePending(user(202L, null), secondTask.getId());
        fixture.adapter.returnToNode(user(202L, null), second, "first_review", "请重新审核", Map.of());
        var returned = processEngine.getTaskService().createTaskQuery()
            .processInstanceId(mapping.getProcessInstanceId()).singleResult();
        assertThat(returned.getTaskDefinitionKey()).isEqualTo("first_review");
        assertThat(returned.getAssignee()).isEqualTo("101");

        fixture.adapter.complete(user(101L, null), fixture.adapter.requirePending(user(101L, null), returned.getId()),
            true, "再次通过", Map.of());
        var finalReview = processEngine.getTaskService().createTaskQuery()
            .processInstanceId(mapping.getProcessInstanceId()).singleResult();
        fixture.adapter.complete(user(202L, null), fixture.adapter.requirePending(user(202L, null), finalReview.getId()),
            true, "最终通过", Map.of());

        assertThat(processEngine.getRuntimeService().createProcessInstanceQuery()
            .processInstanceId(mapping.getProcessInstanceId()).count()).isZero();
        assertThat(mapping.getBusinessKey()).isEqualTo("task_submission:501");
    }

    @Test
    void realGroupMemberCanHandleCandidateGroupTask() {
        Fixture fixture = fixture(List.of(9L), List.of());
        var deployment = fixture.adapter.publish("tenant-a", "task_approval_group", "组审批", List.of(
            new ApprovalProcessNode("group_review", "组内审批", null, "group_9")
        ));
        var mapping = fixture.adapter.start(new ApprovalWorkflowStart(
            "tenant-a", 502L, 602L, deployment.processDefinitionId(), 99L));
        var task = processEngine.getTaskService().createTaskQuery()
            .processInstanceId(mapping.getProcessInstanceId()).singleResult();

        var candidate = user(303L, 9L);
        // 候选组 group_9 在任务创建时展开为组成员，全部记为参与人
        assertThat(recorded("tenant-a", "502", 303L, "candidate")).isTrue();
        assertThat(recorded("tenant-a", "502", 304L, "candidate")).isTrue();
        assertThat(fixture.adapter.requirePending(candidate, task.getId()).nodeKey()).isEqualTo("group_review");
        fixture.adapter.complete(candidate, fixture.adapter.requirePending(candidate, task.getId()),
            true, "组审批通过", Map.of());
        assertThat(processEngine.getRuntimeService().createProcessInstanceQuery()
            .processInstanceId(mapping.getProcessInstanceId()).count()).isZero();
    }

    @Test
    void userInTwoGroupsCanHandleTasksOfBothGroups() {
        Fixture fixture = fixture(List.of(11L, 12L), List.of(), List.of());
        var first = fixture.adapter.publish("tenant-a", "task_approval_group_11", "11 组审批", List.of(
            new ApprovalProcessNode("group_11_review", "11 组审批", null, "group_11")));
        var second = fixture.adapter.publish("tenant-a", "task_approval_group_12", "12 组审批", List.of(
            new ApprovalProcessNode("group_12_review", "12 组审批", null, "group_12")));
        var firstMapping = fixture.adapter.start(new ApprovalWorkflowStart(
            "tenant-a", 504L, 604L, first.processDefinitionId(), 99L));
        var secondMapping = fixture.adapter.start(new ApprovalWorkflowStart(
            "tenant-a", 505L, 605L, second.processDefinitionId(), 99L));
        var firstTask = processEngine.getTaskService().createTaskQuery()
            .processInstanceId(firstMapping.getProcessInstanceId()).singleResult();
        var secondTask = processEngine.getTaskService().createTaskQuery()
            .processInstanceId(secondMapping.getProcessInstanceId()).singleResult();

        // 主组是 11，另兼任 12 组：两个组的候选任务都能看到、都能处理
        var member = user(305L, 11L);
        assertThat(fixture.adapter.listPending(member)).extracting(ApprovalWorkflowTask::id)
            .contains(firstTask.getId(), secondTask.getId());
        fixture.adapter.complete(member, fixture.adapter.requirePending(member, firstTask.getId()),
            true, "11 组通过", Map.of());
        fixture.adapter.complete(member, fixture.adapter.requirePending(member, secondTask.getId()),
            true, "12 组通过", Map.of());
        assertThat(processEngine.getRuntimeService().createProcessInstanceQuery()
            .processInstanceIds(Set.of(firstMapping.getProcessInstanceId(), secondMapping.getProcessInstanceId()))
            .count()).isZero();
    }

    @Test
    void sameRoleCodeInAnotherTenantCannotSeeOrHandleTask() {
        Fixture tenantB = fixture(List.of(), List.of(72L), List.of(role(72L, "tenant-b", "auditor")));
        var deployment = tenantB.adapter.publish("tenant-b", "task_approval_role_tenant_b", "B 租户角色审批", List.of(
            new ApprovalProcessNode("role_review", "角色审批", null, "role_auditor")));
        var mapping = tenantB.adapter.start(new ApprovalWorkflowStart(
            "tenant-b", 506L, 606L, deployment.processDefinitionId(), TENANT_B_USER));
        var task = processEngine.getTaskService().createTaskQuery()
            .processInstanceId(mapping.getProcessInstanceId()).singleResult();
        assertThat(task.getTenantId()).isEqualTo("tenant-b");
        // 候选组 role_auditor 只展开为 B 租户持有该角色的用户
        assertThat(recorded("tenant-b", "506", TENANT_B_USER, "candidate")).isTrue();
        assertThat(RECORDED).noneMatch(row -> "506".equals(row.getBusinessId()) && !"tenant-b".equals(row.getTenantId()));

        // A 租户也有编码为 auditor 的角色，候选组 token 同为 role_auditor
        Fixture tenantA = fixture(List.of(), List.of(71L), List.of(role(71L, "tenant-a", "auditor")));
        var outsider = user(104L, null);
        assertThat(tenantA.adapter.listPending(outsider)).extracting(ApprovalWorkflowTask::id)
            .doesNotContain(task.getId());
        assertNotFound(() -> tenantA.adapter.requirePending(outsider, task.getId()));
        // 直接拿任务 ID 构造请求也处理不了
        var forged = new ApprovalWorkflowTask(task.getId(), task.getProcessInstanceId(), task.getProcessDefinitionId(),
            task.getTaskDefinitionKey(), task.getName(), 506L, 606L, null);
        assertNotFound(() -> tenantA.adapter.complete(outsider, forged, true, "越权通过", Map.of()));
        assertNotFound(() -> tenantA.adapter.returnToNode(outsider, forged, "role_review", "越权退回", Map.of()));
        assertThat(processEngine.getTaskService().createTaskQuery().taskId(task.getId()).singleResult().getAssignee())
            .isNull();

        // B 租户持有同名角色的用户正常处理
        var insider = user(TENANT_B_USER, null, "tenant-b");
        assertThat(tenantB.adapter.listPending(insider)).extracting(ApprovalWorkflowTask::id).contains(task.getId());
        tenantB.adapter.complete(insider, tenantB.adapter.requirePending(insider, task.getId()),
            true, "B 租户通过", Map.of());
        assertThat(processEngine.getRuntimeService().createProcessInstanceQuery()
            .processInstanceId(mapping.getProcessInstanceId()).count()).isZero();
    }

    private static boolean recorded(String tenantId, String businessId, Long userId, String role) {
        return RECORDED.stream().anyMatch(row -> tenantId.equals(row.getTenantId())
            && "task_submission".equals(row.getBusinessType()) && businessId.equals(row.getBusinessId())
            && userId.equals(row.getUserId()) && row.getRoles().contains('"' + role + '"'));
    }

    private static ApprovalParticipantService participantService() {
        ApprovalParticipantMapper mapper = proxy(ApprovalParticipantMapper.class, (method, args) -> {
            if ("insert".equals(method)) {
                RECORDED.add((ApprovalParticipant) args[0]);
                return 1;
            }
            if ("selectList".equals(method)) return List.of();
            if ("findUserIdsByRoleCode".equals(method)) {
                return "tenant-b".equals(args[0]) && "auditor".equals(args[1]) ? List.of(TENANT_B_USER) : List.of();
            }
            return defaultValue(methodReturnType(method, ApprovalParticipantMapper.class));
        });
        return new ApprovalParticipantService(mapper);
    }

    private static void assertNotFound(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
            .isInstanceOf(BusinessException.class)
            .satisfies(error -> assertThat(((BusinessException) error).getErrorCode())
                .isEqualTo("APPROVAL_TASK_NOT_FOUND"));
    }

    private static Fixture fixture(List<Long> memberships, List<Long> roleIds) {
        return fixture(memberships, roleIds, List.of());
    }

    private static Fixture fixture(List<Long> memberships, List<Long> roleIds, List<SysRole> roles) {
        AtomicReference<WorkflowBusinessInstance> stored = new AtomicReference<>();
        WorkflowBusinessInstanceMapper businessMapper = proxy(WorkflowBusinessInstanceMapper.class, (method, args) -> {
            if ("insert".equals(method)) {
                stored.set((WorkflowBusinessInstance) args[0]);
                return 1;
            }
            if ("selectOne".equals(method)) return stored.get();
            return defaultValue(methodReturnType(method, WorkflowBusinessInstanceMapper.class));
        });
        UserGroupMembershipMapper membershipMapper = proxy(UserGroupMembershipMapper.class, (method, args) -> {
            if ("findEffectiveActiveBusinessGroupIds".equals(method)) return memberships;
            return defaultValue(methodReturnType(method, UserGroupMembershipMapper.class));
        });
        UserMapper userMapper = proxy(UserMapper.class, (method, args) -> {
            if ("selectById".equals(method)) return activeUser(((Number) args[0]).longValue());
            return defaultValue(methodReturnType(method, UserMapper.class));
        });
        RbacService rbacService = new RbacService(null, null, null, null, null, userMapper) {
            @Override
            public List<Long> getUserRoleIds(Long userId) {
                return roleIds;
            }
        };
        SysRoleMapper roleMapper = proxy(SysRoleMapper.class, (method, args) -> {
            if ("selectBatchIds".equals(method) || "selectByIds".equals(method)) return roles;
            return defaultValue(methodReturnType(method, SysRoleMapper.class));
        });
        ApprovalIdentityService identityService = new ApprovalIdentityService(processEngine.getTaskService(),
            businessMapper, membershipMapper, null, userMapper, rbacService, roleMapper);
        TaskApprovalWorkflowAdapter adapter = new TaskApprovalWorkflowAdapter(
            processEngine.getRepositoryService(), processEngine.getRuntimeService(), processEngine.getTaskService(),
            businessMapper, identityService, PARTICIPANTS);
        return new Fixture(adapter);
    }

    private static SecurityUser user(Long userId, Long groupId) {
        return user(userId, groupId, "tenant-a");
    }

    private static SecurityUser user(Long userId, Long groupId, String tenantId) {
        return new SecurityUser(userId, "user-" + userId, "", tenantId, groupId, "group",
            Set.of("workflow:approve", "work_item:approve", "work_item:read"));
    }

    /** 账号都是启用状态；TENANT_B_USER 属于 tenant-b，其余属于 tenant-a。 */
    private static User activeUser(Long userId) {
        User user = new User();
        user.setId(userId);
        user.setTenantId(TENANT_B_USER.equals(userId) ? "tenant-b" : "tenant-a");
        user.setStatus(1);
        return user;
    }

    private static SysRole role(Long id, String tenantId, String code) {
        SysRole role = new SysRole();
        role.setId(id);
        role.setTenantId(tenantId);
        role.setCode(code);
        role.setIsDeleted(false);
        return role;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Invocation invocation) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "toString" -> type.getSimpleName() + "Proxy";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> null;
                    };
                }
                return invocation.invoke(method.getName(), args == null ? new Object[0] : args);
            });
    }

    private static Class<?> methodReturnType(String methodName, Class<?> type) {
        for (var method : type.getMethods()) if (method.getName().equals(methodName)) return method.getReturnType();
        return Object.class;
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return 0;
    }

    private record Fixture(TaskApprovalWorkflowAdapter adapter) { }

    @FunctionalInterface
    private interface Invocation {
        Object invoke(String method, Object[] args);
    }
}
