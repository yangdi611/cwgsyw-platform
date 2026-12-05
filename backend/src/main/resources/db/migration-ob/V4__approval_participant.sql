-- YAN-132: 流程参与人（与 PostgreSQL V114__approval_participant.sql 对应）。
-- OB CE 不允许 JSON 列带默认值，roles 由应用写入，读取时空值按 [] 处理。

CREATE TABLE `approval_participant` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `tenant_id` VARCHAR(64) NOT NULL,
  `business_type` VARCHAR(100) NOT NULL,
  `business_id` VARCHAR(100) NOT NULL,
  `user_id` BIGINT NOT NULL,
  `roles` JSON NULL,
  `first_round_id` BIGINT NULL,
  `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `updated_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_approval_participant` (`tenant_id`, `business_type`, `business_id`, `user_id`),
  KEY `idx_approval_participant_user` (`tenant_id`, `user_id`, `business_type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
