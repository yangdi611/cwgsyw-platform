package com.cwgsyw.platform.module.workflow.participant;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ApprovalParticipantMapper extends BaseMapper<ApprovalParticipant> {

    /**
     * 本租户内有效持有该角色的用户，生效条件与 {@code RoleAssignmentMapper.findEffectiveRoleIds} 一致：
     * 在有效期内；组范围的授权要求组仍是业务组且用户仍是组成员；账号未删除。
     */
    @Select("""
        SELECT DISTINCT ra.user_id FROM sys_role_assignment ra
        JOIN sys_role r ON r.id = ra.role_id
          AND r.tenant_id = ra.tenant_id
          AND r.is_deleted = false
        JOIN sys_user u ON u.id = ra.user_id
          AND u.tenant_id = ra.tenant_id
          AND u.is_deleted = false
        WHERE ra.tenant_id = #{tenantId}
          AND r.code = #{roleCode}
          AND ra.is_deleted = false
          AND (ra.valid_from IS NULL OR ra.valid_from <= NOW())
          AND (ra.valid_until IS NULL OR ra.valid_until > NOW())
          AND (
            ra.scope_type IN ('platform', 'tenant')
            OR (
              ra.scope_type = 'group'
              AND ra.scope_id IS NOT NULL
              AND EXISTS (
                SELECT 1 FROM sys_group g
                WHERE g.id = ra.scope_id
                  AND g.tenant_id = ra.tenant_id
                  AND g.is_deleted = false
                  AND g.group_type = 'business'
              )
              AND EXISTS (
                SELECT 1 FROM sys_user_group_membership gm
                WHERE gm.tenant_id = ra.tenant_id
                  AND gm.user_id = ra.user_id
                  AND gm.group_id = ra.scope_id
                  AND gm.is_deleted = false
              )
            )
          )
        """)
    List<Long> findUserIdsByRoleCode(@Param("tenantId") String tenantId, @Param("roleCode") String roleCode);
}
