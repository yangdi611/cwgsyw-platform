-- OceanBase CE 4.3.5 LTS (MySQL mode) integrity procedures and triggers
-- Replaces PostgreSQL V72/V74/V77/V92/V109 PL/pgSQL functions and triggers.
-- All business integrity errors use SIGNAL SQLSTATE '23000' so Spring maps them to
-- DataIntegrityViolationException and GlobalExceptionHandler returns the exact 409/400 error codes.

DELIMITER //

DROP PROCEDURE IF EXISTS require_active_business_group //
CREATE PROCEDURE require_active_business_group(
    IN p_tenant_id VARCHAR(64),
    IN p_group_id BIGINT
)
BEGIN
    DECLARE v_found INT DEFAULT 0;
    IF p_group_id IS NOT NULL THEN
        SELECT COUNT(*) INTO v_found
        FROM sys_group
        WHERE tenant_id = p_tenant_id
          AND id = p_group_id
          AND is_deleted = 0
          AND group_type = 'business'
        FOR UPDATE;

        IF v_found = 0 THEN
            SIGNAL SQLSTATE '23000' SET MESSAGE_TEXT = 'GROUP_REFERENCE_INACTIVE';
        END IF;
    END IF;
END //

DROP PROCEDURE IF EXISTS require_active_visible_groups //
CREATE PROCEDURE require_active_visible_groups(
    IN p_tenant_id VARCHAR(64),
    IN p_visible_groups JSON,
    IN p_owner_group_id BIGINT
)
BEGIN
    DECLARE v_invalid_cnt INT DEFAULT 0;
    DECLARE v_inactive_cnt INT DEFAULT 0;

    IF p_visible_groups IS NULL OR JSON_TYPE(p_visible_groups) <> 'ARRAY' THEN
        SIGNAL SQLSTATE '23000' SET MESSAGE_TEXT = 'GROUP_REFERENCE_INVALID';
    END IF;

    IF p_owner_group_id IS NOT NULL THEN
        CALL require_active_business_group(p_tenant_id, p_owner_group_id);
    END IF;

    SELECT COUNT(*) INTO v_invalid_cnt
    FROM JSON_TABLE(p_visible_groups, '$[*]' COLUMNS (
        raw_val JSON PATH '$',
        txt_val VARCHAR(64) PATH '$'
    )) jt
    WHERE JSON_TYPE(jt.raw_val) NOT IN ('INTEGER', 'STRING')
       OR jt.txt_val IS NULL
       OR jt.txt_val NOT REGEXP '^[1-9][0-9]*$';

    IF v_invalid_cnt > 0 THEN
        SIGNAL SQLSTATE '23000' SET MESSAGE_TEXT = 'GROUP_REFERENCE_INVALID';
    END IF;

    SELECT COUNT(*) INTO v_inactive_cnt
    FROM JSON_TABLE(p_visible_groups, '$[*]' COLUMNS (
        txt_val VARCHAR(64) PATH '$'
    )) jt
    WHERE NOT EXISTS (
        SELECT 1
        FROM sys_group g
        WHERE g.tenant_id = p_tenant_id
          AND g.id = CAST(jt.txt_val AS UNSIGNED)
          AND g.is_deleted = 0
          AND g.group_type = 'business'
    );

    IF v_inactive_cnt > 0 THEN
        SIGNAL SQLSTATE '23000' SET MESSAGE_TEXT = 'GROUP_REFERENCE_INACTIVE';
    END IF;
END //

-- 1. sys_user (group_id)
DROP TRIGGER IF EXISTS trg_sys_user_active_group_ins //
CREATE TRIGGER trg_sys_user_active_group_ins
BEFORE INSERT ON sys_user FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_sys_user_active_group_upd //
CREATE TRIGGER trg_sys_user_active_group_upd
BEFORE UPDATE ON sys_user FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.group_id <=> NEW.group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

-- 2. sys_user_group_membership (group_id)
DROP TRIGGER IF EXISTS trg_sys_user_group_membership_active_group_ins //
CREATE TRIGGER trg_sys_user_group_membership_active_group_ins
BEFORE INSERT ON sys_user_group_membership FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_sys_user_group_membership_active_group_upd //
CREATE TRIGGER trg_sys_user_group_membership_active_group_upd
BEFORE UPDATE ON sys_user_group_membership FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.group_id <=> NEW.group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

-- 3. sys_role_assignment (scope_type='group', scope_id)
DROP TRIGGER IF EXISTS trg_sys_role_assignment_active_group_ins //
CREATE TRIGGER trg_sys_role_assignment_active_group_ins
BEFORE INSERT ON sys_role_assignment FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.scope_type = 'group' AND NEW.scope_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.scope_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_sys_role_assignment_active_group_upd //
CREATE TRIGGER trg_sys_role_assignment_active_group_upd
BEFORE UPDATE ON sys_role_assignment FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.scope_type = 'group' AND NEW.scope_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND OLD.scope_type = 'group' AND (OLD.scope_id <=> NEW.scope_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.scope_id);
    END IF;
END //

-- 4. device (group_id)
DROP TRIGGER IF EXISTS trg_device_active_group_ins //
CREATE TRIGGER trg_device_active_group_ins
BEFORE INSERT ON device FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_device_active_group_upd //
CREATE TRIGGER trg_device_active_group_upd
BEFORE UPDATE ON device FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.group_id <=> NEW.group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

-- 5. device_credential (group_id)
DROP TRIGGER IF EXISTS trg_device_credential_active_group_ins //
CREATE TRIGGER trg_device_credential_active_group_ins
BEFORE INSERT ON device_credential FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_device_credential_active_group_upd //
CREATE TRIGGER trg_device_credential_active_group_upd
BEFORE UPDATE ON device_credential FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.group_id <=> NEW.group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

-- 6. ip_pool (group_id)
DROP TRIGGER IF EXISTS trg_ip_pool_active_group_ins //
CREATE TRIGGER trg_ip_pool_active_group_ins
BEFORE INSERT ON ip_pool FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_ip_pool_active_group_upd //
CREATE TRIGGER trg_ip_pool_active_group_upd
BEFORE UPDATE ON ip_pool FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.group_id <=> NEW.group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

-- 7. ops_duty_roster (group_id)
DROP TRIGGER IF EXISTS trg_ops_duty_roster_active_group_ins //
CREATE TRIGGER trg_ops_duty_roster_active_group_ins
BEFORE INSERT ON ops_duty_roster FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_ops_duty_roster_active_group_upd //
CREATE TRIGGER trg_ops_duty_roster_active_group_upd
BEFORE UPDATE ON ops_duty_roster FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.group_id <=> NEW.group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

-- 8. wiki_space (owner_group_id)
DROP TRIGGER IF EXISTS trg_wiki_space_owner_active_group_ins //
CREATE TRIGGER trg_wiki_space_owner_active_group_ins
BEFORE INSERT ON wiki_space FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.owner_group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.owner_group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_wiki_space_owner_active_group_upd //
CREATE TRIGGER trg_wiki_space_owner_active_group_upd
BEFORE UPDATE ON wiki_space FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.owner_group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.owner_group_id <=> NEW.owner_group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.owner_group_id);
    END IF;
END //

-- 9. wiki_page (owner_group_id)
DROP TRIGGER IF EXISTS trg_wiki_page_owner_active_group_ins //
CREATE TRIGGER trg_wiki_page_owner_active_group_ins
BEFORE INSERT ON wiki_page FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.owner_group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.owner_group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_wiki_page_owner_active_group_upd //
CREATE TRIGGER trg_wiki_page_owner_active_group_upd
BEFORE UPDATE ON wiki_page FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.owner_group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.owner_group_id <=> NEW.owner_group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.owner_group_id);
    END IF;
END //

-- 10. shared_folder (owner_group_id)
DROP TRIGGER IF EXISTS trg_shared_folder_owner_active_group_ins //
CREATE TRIGGER trg_shared_folder_owner_active_group_ins
BEFORE INSERT ON shared_folder FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.owner_group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.owner_group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_shared_folder_owner_active_group_upd //
CREATE TRIGGER trg_shared_folder_owner_active_group_upd
BEFORE UPDATE ON shared_folder FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.owner_group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.owner_group_id <=> NEW.owner_group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.owner_group_id);
    END IF;
END //

-- 11. resource_acl_entry (subject_type='group', subject_id)
DROP TRIGGER IF EXISTS trg_resource_acl_entry_active_group_ins //
CREATE TRIGGER trg_resource_acl_entry_active_group_ins
BEFORE INSERT ON resource_acl_entry FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.subject_type = 'group' AND NEW.subject_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.subject_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_resource_acl_entry_active_group_upd //
CREATE TRIGGER trg_resource_acl_entry_active_group_upd
BEFORE UPDATE ON resource_acl_entry FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.subject_type = 'group' AND NEW.subject_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND OLD.subject_type = 'group' AND (OLD.subject_id <=> NEW.subject_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.subject_id);
    END IF;
END //

-- 12. wiki_page_acl (subject_type='group', subject_id)
DROP TRIGGER IF EXISTS trg_wiki_page_acl_active_group_ins //
CREATE TRIGGER trg_wiki_page_acl_active_group_ins
BEFORE INSERT ON wiki_page_acl FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.subject_type = 'group' AND NEW.subject_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.subject_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_wiki_page_acl_active_group_upd //
CREATE TRIGGER trg_wiki_page_acl_active_group_upd
BEFORE UPDATE ON wiki_page_acl FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.subject_type = 'group' AND NEW.subject_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND OLD.subject_type = 'group' AND (OLD.subject_id <=> NEW.subject_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.subject_id);
    END IF;
END //

-- 13. wiki_space_acl (subject_type='group', subject_id)
DROP TRIGGER IF EXISTS trg_wiki_space_acl_active_group_ins //
CREATE TRIGGER trg_wiki_space_acl_active_group_ins
BEFORE INSERT ON wiki_space_acl FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.subject_type = 'group' AND NEW.subject_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.subject_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_wiki_space_acl_active_group_upd //
CREATE TRIGGER trg_wiki_space_acl_active_group_upd
BEFORE UPDATE ON wiki_space_acl FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.subject_type = 'group' AND NEW.subject_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND OLD.subject_type = 'group' AND (OLD.subject_id <=> NEW.subject_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.subject_id);
    END IF;
END //

-- 14. shared_folder_acl (subject_type='group', subject_id)
DROP TRIGGER IF EXISTS trg_shared_folder_acl_active_group_ins //
CREATE TRIGGER trg_shared_folder_acl_active_group_ins
BEFORE INSERT ON shared_folder_acl FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.subject_type = 'group' AND NEW.subject_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.subject_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_shared_folder_acl_active_group_upd //
CREATE TRIGGER trg_shared_folder_acl_active_group_upd
BEFORE UPDATE ON shared_folder_acl FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.subject_type = 'group' AND NEW.subject_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND OLD.subject_type = 'group' AND (OLD.subject_id <=> NEW.subject_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.subject_id);
    END IF;
END //

-- 15. shared_file (visible_groups + owner_group_id)
DROP TRIGGER IF EXISTS trg_shared_file_active_groups_ins //
CREATE TRIGGER trg_shared_file_active_groups_ins
BEFORE INSERT ON shared_file FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 THEN
        CALL require_active_visible_groups(NEW.tenant_id, COALESCE(NEW.visible_groups, CAST('[]' AS JSON)), NEW.owner_group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_shared_file_active_groups_upd //
CREATE TRIGGER trg_shared_file_active_groups_upd
BEFORE UPDATE ON shared_file FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0
       AND (COALESCE(OLD.is_deleted, 0) = 1
            OR NOT (OLD.tenant_id <=> NEW.tenant_id)
            OR NOT (OLD.owner_group_id <=> NEW.owner_group_id)
            OR NOT (CAST(COALESCE(OLD.visible_groups, CAST('[]' AS JSON)) AS CHAR) <=> CAST(COALESCE(NEW.visible_groups, CAST('[]' AS JSON)) AS CHAR))) THEN
        CALL require_active_visible_groups(NEW.tenant_id, COALESCE(NEW.visible_groups, CAST('[]' AS JSON)), NEW.owner_group_id);
    END IF;
END //

-- 16. task_template (owner_group_id)
DROP TRIGGER IF EXISTS trg_task_template_owner_active_group_ins //
CREATE TRIGGER trg_task_template_owner_active_group_ins
BEFORE INSERT ON task_template FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.owner_group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.owner_group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_task_template_owner_active_group_upd //
CREATE TRIGGER trg_task_template_owner_active_group_upd
BEFORE UPDATE ON task_template FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.owner_group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.owner_group_id <=> NEW.owner_group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.owner_group_id);
    END IF;
END //

-- 17. approval_scheme (owner_group_id)
DROP TRIGGER IF EXISTS trg_approval_scheme_owner_active_group_ins //
CREATE TRIGGER trg_approval_scheme_owner_active_group_ins
BEFORE INSERT ON approval_scheme FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.owner_group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.owner_group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_approval_scheme_owner_active_group_upd //
CREATE TRIGGER trg_approval_scheme_owner_active_group_upd
BEFORE UPDATE ON approval_scheme FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.owner_group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.owner_group_id <=> NEW.owner_group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.owner_group_id);
    END IF;
END //

-- 18. task_instance (group_id)
DROP TRIGGER IF EXISTS trg_task_instance_active_group_ins //
CREATE TRIGGER trg_task_instance_active_group_ins
BEFORE INSERT ON task_instance FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_task_instance_active_group_upd //
CREATE TRIGGER trg_task_instance_active_group_upd
BEFORE UPDATE ON task_instance FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.group_id <=> NEW.group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.group_id);
    END IF;
END //

-- 19. task_analytics_dashboard (owner_group_id)
DROP TRIGGER IF EXISTS trg_task_analytics_dashboard_owner_active_group_ins //
CREATE TRIGGER trg_task_analytics_dashboard_owner_active_group_ins
BEFORE INSERT ON task_analytics_dashboard FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.owner_group_id IS NOT NULL THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.owner_group_id);
    END IF;
END //

DROP TRIGGER IF EXISTS trg_task_analytics_dashboard_owner_active_group_upd //
CREATE TRIGGER trg_task_analytics_dashboard_owner_active_group_upd
BEFORE UPDATE ON task_analytics_dashboard FOR EACH ROW
BEGIN
    IF COALESCE(NEW.is_deleted, 0) = 0 AND NEW.owner_group_id IS NOT NULL
       AND NOT (COALESCE(OLD.is_deleted, 0) = 0 AND (OLD.owner_group_id <=> NEW.owner_group_id) AND (OLD.tenant_id <=> NEW.tenant_id)) THEN
        CALL require_active_business_group(NEW.tenant_id, NEW.owner_group_id);
    END IF;
END //

-- 20. wiki_page sibling title integrity (replaces V77)
DROP TRIGGER IF EXISTS trg_wiki_page_sibling_title_integrity_ins //
CREATE TRIGGER trg_wiki_page_sibling_title_integrity_ins
BEFORE INSERT ON wiki_page FOR EACH ROW
BEGIN
    DECLARE v_conflict INT DEFAULT 0;
    SET NEW.title = TRIM(NEW.title);
    IF NEW.title = '' THEN
        SIGNAL SQLSTATE '23000' SET MESSAGE_TEXT = 'WIKI_PAGE_TITLE_REQUIRED';
    END IF;
    IF CHAR_LENGTH(NEW.title) > 255 THEN
        SIGNAL SQLSTATE '23000' SET MESSAGE_TEXT = 'WIKI_PAGE_TITLE_TOO_LONG';
    END IF;
    IF COALESCE(NEW.is_deleted, 0) = 0 THEN
        SELECT COUNT(*) INTO v_conflict
        FROM wiki_page page
        WHERE page.tenant_id = NEW.tenant_id
          AND page.space_id = NEW.space_id
          AND (page.parent_id <=> NEW.parent_id)
          AND page.title = NEW.title
          AND page.is_deleted = 0;
        IF v_conflict > 0 THEN
            SIGNAL SQLSTATE '23000' SET MESSAGE_TEXT = 'WIKI_PAGE_SIBLING_TITLE_CONFLICT';
        END IF;
    END IF;
END //

DROP TRIGGER IF EXISTS trg_wiki_page_sibling_title_integrity_upd //
CREATE TRIGGER trg_wiki_page_sibling_title_integrity_upd
BEFORE UPDATE ON wiki_page FOR EACH ROW
BEGIN
    DECLARE v_conflict INT DEFAULT 0;
    IF NOT ((NEW.tenant_id <=> OLD.tenant_id)
            AND (NEW.space_id <=> OLD.space_id)
            AND (NEW.parent_id <=> OLD.parent_id)
            AND (NEW.title <=> OLD.title)
            AND (COALESCE(NEW.is_deleted, 0) = COALESCE(OLD.is_deleted, 0))) THEN
        SET NEW.title = TRIM(NEW.title);
        IF NEW.title = '' THEN
            SIGNAL SQLSTATE '23000' SET MESSAGE_TEXT = 'WIKI_PAGE_TITLE_REQUIRED';
        END IF;
        IF CHAR_LENGTH(NEW.title) > 255 THEN
            SIGNAL SQLSTATE '23000' SET MESSAGE_TEXT = 'WIKI_PAGE_TITLE_TOO_LONG';
        END IF;
        IF COALESCE(NEW.is_deleted, 0) = 0 THEN
            SELECT COUNT(*) INTO v_conflict
            FROM wiki_page page
            WHERE page.tenant_id = NEW.tenant_id
              AND page.space_id = NEW.space_id
              AND (page.parent_id <=> NEW.parent_id)
              AND page.title = NEW.title
              AND page.is_deleted = 0
              AND NOT (page.id <=> NEW.id);
            IF v_conflict > 0 THEN
                SIGNAL SQLSTATE '23000' SET MESSAGE_TEXT = 'WIKI_PAGE_SIBLING_TITLE_CONFLICT';
            END IF;
        END IF;
    END IF;
END //

DELIMITER ;
