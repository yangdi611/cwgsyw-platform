package com.cwgsyw.platform.module.workflow.identity;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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
import com.cwgsyw.platform.module.workflow.template.TemplateApproverResolver;
import com.cwgsyw.platform.security.SecurityUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.flowable.task.api.TaskQuery;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 审批身份的唯一来源：用户有哪些候选组 token、是不是组长、能不能看到和处理某个 Flowable 任务。
 *
 * <p>Flowable 的待办查询不区分租户，而 {@code role_*} 这类候选组在不同租户之间同名。
 * 所以这里的所有任务查询和候选人判断都先按租户过滤，无法归属租户的任务对所有人不可见。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ApprovalIdentityService {

    /** 候选组的取值范围。 */
    public enum GroupScope {
        /** 只取用户自己的组成员关系和主组（任务审批）。 */
        MEMBERSHIPS,
        /** 在成员关系之外，{@code tenant}/{@code platform} 范围的用户还取租户内全部组（通用业务流程的原有规则）。 */
        MEMBERSHIPS_AND_SCOPE
    }

    static final String LEADER = "leader";
    private static final int ACTIVE_STATUS = 1;
    private static final int IN_CHUNK = 500;

    private final TaskService taskService;
    private final WorkflowBusinessInstanceMapper businessInstanceMapper;
    private final UserGroupMembershipMapper membershipMapper;
    private final GroupMapper groupMapper;
    private final UserMapper userMapper;
    private final RbacService rbacService;
    private final SysRoleMapper roleMapper;

    /** 账号存在、属于该租户、未删除且处于启用状态。 */
    public boolean isActiveUser(String tenantId, Long userId) {
        if (!StringUtils.hasText(tenantId) || userId == null) return false;
        User user = userMapper.selectById(userId);
        return user != null && tenantId.equals(user.getTenantId())
            && !Boolean.TRUE.equals(user.getIsDeleted())
            && Integer.valueOf(ACTIVE_STATUS).equals(user.getStatus());
    }

    /** 用户的候选组 token（{@code group_{id}}、{@code role_{code}}）；账号无效时为空。 */
    public List<String> candidateGroupTokens(SecurityUser user, GroupScope scope) {
        if (user == null || !isActiveUser(user.getTenantId(), user.getUserId())) return List.of();
        return tokens(user, scope);
    }

    /** {@code Group.leaderId} 是该用户，或该用户在组内的成员关系角色是 leader；不区分正副职。 */
    public boolean isGroupLeader(String tenantId, Long userId, Long groupId) {
        if (groupId == null || !isActiveUser(tenantId, userId)) return false;
        Group group = groupMapper.findByTenantAndIdIncludingDeleted(tenantId, groupId);
        if (group == null) return false;
        if (userId.equals(group.getLeaderId())) return true;
        Long leaders = membershipMapper.selectCount(new LambdaQueryWrapper<UserGroupMembership>()
            .eq(UserGroupMembership::getTenantId, tenantId)
            .eq(UserGroupMembership::getGroupId, groupId)
            .eq(UserGroupMembership::getUserId, userId)
            .eq(UserGroupMembership::getMembershipRole, LEADER));
        return leaders != null && leaders > 0;
    }

    /** 当前用户作为处理人或候选人的待办，已按租户过滤，按创建时间倒序。 */
    public List<Task> pendingTasks(SecurityUser user, GroupScope scope) {
        if (user == null || !isActiveUser(user.getTenantId(), user.getUserId())) return List.of();
        List<Task> tasks = candidateQuery(taskService.createTaskQuery(), String.valueOf(user.getUserId()),
            tokens(user, scope)).orderByTaskCreateTime().desc().list();
        return visibleInTenant(user.getTenantId(), tasks);
    }

    /** 当前用户所在候选组的待办（不含只分给个人的任务），已按租户过滤。 */
    public List<Task> groupTasks(SecurityUser user, GroupScope scope) {
        List<String> groups = candidateGroupTokens(user, scope);
        if (groups.isEmpty()) return List.of();
        List<Task> tasks = taskService.createTaskQuery().taskCandidateGroupIn(groups)
            .orderByTaskCreateTime().desc().list();
        return visibleInTenant(user.getTenantId(), tasks);
    }

    /** 某张单据（按 businessKey）上，当前用户作为处理人或候选人的运行中任务，已按租户过滤。 */
    public List<Task> candidateTasksForBusiness(SecurityUser user, GroupScope scope, String businessKey) {
        if (user == null || !StringUtils.hasText(businessKey) || !isActiveUser(user.getTenantId(), user.getUserId())) {
            return List.of();
        }
        List<Task> tasks = candidateQuery(taskService.createTaskQuery().processInstanceBusinessKey(businessKey),
            String.valueOf(user.getUserId()), tokens(user, scope)).orderByTaskCreateTime().asc().list();
        return visibleInTenant(user.getTenantId(), tasks);
    }

    /** 当前用户正在审批（是运行中任务的处理人或候选人）的该类型单据 ID，按业务映射表归属，限本租户。 */
    public List<String> candidateBusinessIds(SecurityUser user, GroupScope scope, String businessType) {
        if (user == null || !StringUtils.hasText(businessType)) return List.of();
        Set<String> processInstanceIds = new LinkedHashSet<>();
        for (Task task : pendingTasks(user, scope)) {
            if (task.getProcessInstanceId() != null) processInstanceIds.add(task.getProcessInstanceId());
        }
        if (processInstanceIds.isEmpty()) return List.of();
        List<String> ids = new ArrayList<>(processInstanceIds);
        Set<String> businessIds = new LinkedHashSet<>();
        for (int from = 0; from < ids.size(); from += IN_CHUNK) {
            List<WorkflowBusinessInstance> rows = businessInstanceMapper.selectList(
                new LambdaQueryWrapper<WorkflowBusinessInstance>()
                    .select(WorkflowBusinessInstance::getBusinessId)
                    .eq(WorkflowBusinessInstance::getTenantId, user.getTenantId())
                    .eq(WorkflowBusinessInstance::getBusinessType, businessType)
                    .in(WorkflowBusinessInstance::getProcessInstanceId,
                        ids.subList(from, Math.min(ids.size(), from + IN_CHUNK))));
            if (rows != null) rows.stream().map(WorkflowBusinessInstance::getBusinessId)
                .filter(Objects::nonNull).forEach(businessIds::add);
        }
        return new ArrayList<>(businessIds);
    }

    /** 任务属于用户所在租户，且用户是处理人、候选人或在候选组内。 */
    public boolean isCandidate(Task task, SecurityUser user, GroupScope scope) {
        if (task == null || user == null || !belongsToTenant(user.getTenantId(), task)) return false;
        if (!isActiveUser(user.getTenantId(), user.getUserId())) return false;
        String userId = String.valueOf(user.getUserId());
        if (userId.equals(task.getAssignee())) return true;
        return candidateQuery(taskService.createTaskQuery().taskId(task.getId()), userId, tokens(user, scope))
            .count() > 0;
    }

    public boolean belongsToTenant(String tenantId, Task task) {
        return task != null && !visibleInTenant(tenantId, List.of(task)).isEmpty();
    }

    /**
     * 只保留属于该租户的任务：任务自带租户时以它为准；没有租户的旧流程按业务映射表归属；都没有的丢弃。
     */
    public List<Task> visibleInTenant(String tenantId, List<Task> tasks) {
        if (!StringUtils.hasText(tenantId) || tasks == null || tasks.isEmpty()) return List.of();
        Set<String> untenanted = new LinkedHashSet<>();
        for (Task task : tasks) {
            if (!StringUtils.hasText(task.getTenantId()) && task.getProcessInstanceId() != null) {
                untenanted.add(task.getProcessInstanceId());
            }
        }
        Set<String> mapped = mappedProcessInstances(tenantId, untenanted);
        List<Task> visible = new ArrayList<>(tasks.size());
        for (Task task : tasks) {
            boolean inTenant = StringUtils.hasText(task.getTenantId())
                ? tenantId.equals(task.getTenantId())
                : mapped.contains(task.getProcessInstanceId());
            if (inTenant) visible.add(task);
        }
        return visible;
    }

    private Set<String> mappedProcessInstances(String tenantId, Set<String> processInstanceIds) {
        if (processInstanceIds.isEmpty()) return Set.of();
        List<String> ids = new ArrayList<>(processInstanceIds);
        Set<String> mapped = new HashSet<>();
        for (int from = 0; from < ids.size(); from += IN_CHUNK) {
            List<String> chunk = ids.subList(from, Math.min(ids.size(), from + IN_CHUNK));
            List<WorkflowBusinessInstance> rows = businessInstanceMapper.selectList(
                new LambdaQueryWrapper<WorkflowBusinessInstance>()
                    .select(WorkflowBusinessInstance::getProcessInstanceId)
                    .eq(WorkflowBusinessInstance::getTenantId, tenantId)
                    .in(WorkflowBusinessInstance::getProcessInstanceId, chunk));
            if (rows != null) rows.stream().map(WorkflowBusinessInstance::getProcessInstanceId)
                .filter(Objects::nonNull).forEach(mapped::add);
        }
        return mapped;
    }

    private List<String> tokens(SecurityUser user, GroupScope scope) {
        Set<String> tokens = new LinkedHashSet<>();
        String tenantId = user.getTenantId();
        if (scope == GroupScope.MEMBERSHIPS_AND_SCOPE
                && ("tenant".equals(user.getGroupScope()) || "platform".equals(user.getGroupScope()))) {
            groupMapper.selectList(new LambdaQueryWrapper<Group>()
                    .eq(Group::getTenantId, tenantId)
                    .eq(Group::getIsDeleted, false))
                .stream().map(Group::getId).filter(Objects::nonNull)
                .map(id -> TemplateApproverResolver.GROUP_PREFIX + id).forEach(tokens::add);
        }
        List<Long> memberships = membershipMapper.findEffectiveActiveBusinessGroupIds(tenantId, user.getUserId());
        if (memberships != null) {
            memberships.stream().filter(Objects::nonNull)
                .map(id -> TemplateApproverResolver.GROUP_PREFIX + id).forEach(tokens::add);
        }
        if (user.getGroupId() != null) tokens.add(TemplateApproverResolver.GROUP_PREFIX + user.getGroupId());
        try {
            List<Long> roleIds = rbacService.getUserRoleIds(user.getUserId());
            if (roleIds != null && !roleIds.isEmpty()) {
                roleMapper.selectBatchIds(roleIds).stream()
                    .filter(role -> tenantId.equals(role.getTenantId()) && !Boolean.TRUE.equals(role.getIsDeleted()))
                    .map(SysRole::getCode)
                    .filter(StringUtils::hasText)
                    .map(code -> TemplateApproverResolver.ROLE_PREFIX + code)
                    .forEach(tokens::add);
            }
        } catch (RuntimeException exception) {
            // 角色查询失败只少给权限，不扩大可见范围。
            log.warn("解析用户角色候选组失败 userId={}: {}", user.getUserId(), exception.getMessage());
        }
        return new ArrayList<>(tokens);
    }

    private static TaskQuery candidateQuery(TaskQuery query, String userId, List<String> groups) {
        if (groups.isEmpty()) return query.taskCandidateOrAssigned(userId);
        // 该 Flowable 版本无 taskCandidateOrAssigned(String, List) 重载，用 or() 组合
        return query.or().taskCandidateOrAssigned(userId).taskCandidateGroupIn(groups).endOr();
    }
}
