-- YAN-132: 流程参与人。记录参与过某张单据审批的用户（候选人、审批人），用于审批结束后的只读查看。
-- 只增不删：外协人员的访问通过账号到期收回，不删除记录。

CREATE TABLE approval_participant (
    id              BIGSERIAL    PRIMARY KEY,
    tenant_id       VARCHAR(64)  NOT NULL,
    business_type   VARCHAR(100) NOT NULL,
    business_id     VARCHAR(100) NOT NULL,
    user_id         BIGINT       NOT NULL,
    -- 参与身份：candidate / approver（后续还有 cc / handler / delegate）
    roles           JSONB        NOT NULL DEFAULT '[]',
    first_round_id  BIGINT,
    created_at      TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMP    NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_approval_participant UNIQUE (tenant_id, business_type, business_id, user_id)
);

CREATE INDEX idx_approval_participant_user ON approval_participant (tenant_id, user_id, business_type);

COMMENT ON TABLE approval_participant IS '流程参与人：参与过单据审批的用户可只读查看该单据；只增不删';
COMMENT ON COLUMN approval_participant.roles IS '参与身份数组，如 ["candidate","approver"]';
