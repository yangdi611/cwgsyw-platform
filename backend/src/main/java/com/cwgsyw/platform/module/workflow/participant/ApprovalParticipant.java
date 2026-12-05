package com.cwgsyw.platform.module.workflow.participant;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 流程参与人：参与过某张单据审批的用户（候选人、审批人）。只增不删，用于审批结束后的只读查看。
 *
 * <p>{@code roles} 是 JSON 数组的原始文本（PostgreSQL JSONB / OceanBase JSON），由 {@link ApprovalParticipantService} 读写。
 */
@Data
@TableName("approval_participant")
public class ApprovalParticipant {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String tenantId;
    private String businessType;
    private String businessId;
    private Long userId;
    private String roles;
    private Long firstRoundId;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
