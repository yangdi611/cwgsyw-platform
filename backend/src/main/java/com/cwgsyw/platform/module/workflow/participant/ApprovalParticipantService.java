package com.cwgsyw.platform.module.workflow.participant;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 流程参与人的读写。记录只增不删：已有记录时只把新的参与身份并入 {@code roles}。
 *
 * <p>写入采用“先查后插”，不使用数据库方言的 upsert，也不靠捕获唯一键冲突
 * （PostgreSQL 上冲突会让所在事务整体失效，而记录参与人发生在流程引擎的事务里）。
 * 本类不声明事务，加入调用方的事务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ApprovalParticipantService {

    public static final String ROLE_CANDIDATE = "candidate";
    public static final String ROLE_APPROVER = "approver";

    private static final TypeReference<List<String>> ROLE_LIST = new TypeReference<>() { };
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ApprovalParticipantMapper participantMapper;

    /** 把这些用户记为该单据的参与人；已有记录时并入新的身份。 */
    public void record(String tenantId, String businessType, String businessId, Collection<Long> userIds, String role) {
        if (!StringUtils.hasText(tenantId) || !StringUtils.hasText(businessType) || !StringUtils.hasText(businessId)
                || !StringUtils.hasText(role) || userIds == null) {
            return;
        }
        Set<Long> users = userIds.stream().filter(Objects::nonNull).collect(Collectors.toCollection(LinkedHashSet::new));
        if (users.isEmpty()) return;
        Map<Long, ApprovalParticipant> existing = participantMapper.selectList(new LambdaQueryWrapper<ApprovalParticipant>()
                .eq(ApprovalParticipant::getTenantId, tenantId)
                .eq(ApprovalParticipant::getBusinessType, businessType)
                .eq(ApprovalParticipant::getBusinessId, businessId)
                .in(ApprovalParticipant::getUserId, users))
            .stream().collect(Collectors.toMap(ApprovalParticipant::getUserId, Function.identity(), (a, b) -> a));
        LocalDateTime now = LocalDateTime.now();
        for (Long userId : users) {
            ApprovalParticipant row = existing.get(userId);
            if (row == null) {
                ApprovalParticipant created = new ApprovalParticipant();
                created.setTenantId(tenantId);
                created.setBusinessType(businessType);
                created.setBusinessId(businessId);
                created.setUserId(userId);
                created.setRoles(writeRoles(List.of(role)));
                created.setCreatedAt(now);
                created.setUpdatedAt(now);
                participantMapper.insert(created);
                continue;
            }
            List<String> roles = readRoles(row.getRoles());
            if (roles.contains(role)) continue;
            roles.add(role);
            ApprovalParticipant update = new ApprovalParticipant();
            update.setId(row.getId());
            update.setRoles(writeRoles(roles));
            update.setUpdatedAt(now);
            participantMapper.updateById(update);
        }
    }

    public void record(String tenantId, String businessType, String businessId, Long userId, String role) {
        if (userId != null) record(tenantId, businessType, businessId, List.of(userId), role);
    }

    public boolean isParticipant(String tenantId, String businessType, String businessId, Long userId) {
        if (!StringUtils.hasText(tenantId) || userId == null || !StringUtils.hasText(businessId)) return false;
        Long count = participantMapper.selectCount(new LambdaQueryWrapper<ApprovalParticipant>()
            .eq(ApprovalParticipant::getTenantId, tenantId)
            .eq(ApprovalParticipant::getBusinessType, businessType)
            .eq(ApprovalParticipant::getBusinessId, businessId)
            .eq(ApprovalParticipant::getUserId, userId));
        return count != null && count > 0;
    }

    /** 用户参与过的该类型单据 ID。 */
    public List<String> businessIds(String tenantId, String businessType, Long userId) {
        if (!StringUtils.hasText(tenantId) || userId == null) return List.of();
        List<ApprovalParticipant> rows = participantMapper.selectList(new LambdaQueryWrapper<ApprovalParticipant>()
            .select(ApprovalParticipant::getBusinessId)
            .eq(ApprovalParticipant::getTenantId, tenantId)
            .eq(ApprovalParticipant::getBusinessType, businessType)
            .eq(ApprovalParticipant::getUserId, userId));
        return rows == null ? List.of() : rows.stream().map(ApprovalParticipant::getBusinessId)
            .filter(Objects::nonNull).distinct().toList();
    }

    /** 本租户内有效持有该角色编码的用户。 */
    public List<Long> userIdsWithRole(String tenantId, String roleCode) {
        if (!StringUtils.hasText(tenantId) || !StringUtils.hasText(roleCode)) return List.of();
        List<Long> users = participantMapper.findUserIdsByRoleCode(tenantId, roleCode);
        return users == null ? List.of() : users;
    }

    static List<String> readRoles(String json) {
        if (!StringUtils.hasText(json)) return new ArrayList<>();
        try {
            List<String> roles = JSON.readValue(json, ROLE_LIST);
            return roles == null ? new ArrayList<>() : new ArrayList<>(roles);
        } catch (Exception exception) {
            log.warn("参与人 roles 无法解析，按空处理: {}", exception.getMessage());
            return new ArrayList<>();
        }
    }

    static String writeRoles(List<String> roles) {
        try {
            return JSON.writeValueAsString(roles);
        } catch (Exception exception) {
            throw new IllegalStateException("参与人 roles 序列化失败", exception);
        }
    }
}
