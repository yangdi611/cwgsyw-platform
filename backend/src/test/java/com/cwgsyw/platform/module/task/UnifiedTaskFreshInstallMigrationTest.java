package com.cwgsyw.platform.module.task;

import com.cwgsyw.platform.support.OceanBaseTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UnifiedTaskFreshInstallMigrationTest {

    private static String dbName;
    private static JdbcTemplate jdbcTemplate;

    @BeforeAll
    static void migrateEmptyDatabaseToLatest() {
        dbName = OceanBaseTestSupport.createAndMigrateDatabase("it_fresh_ob");
        jdbcTemplate = new JdbcTemplate(OceanBaseTestSupport.dataSource(dbName));
        // V1 基线 + V2 种子 + V3 触发器 + V4 流程参与人（YAN-132）
        assertEquals(4, count("SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1"));
    }

    @AfterAll
    static void tearDown() {
        OceanBaseTestSupport.dropDatabaseQuietly(dbName);
    }

    @Test
    void freshInstallHasTheSameUnifiedTaskTerminalSchemaAndSeeds() {
        List<String> taskTables = List.of(
            "task_template", "task_template_version", "task_template_field", "task_plan",
            "task_plan_generation", "task_instance", "task_draft", "task_submission",
            "approval_scheme", "approval_scheme_version", "approval_round", "approval_action",
            "task_field_fact", "task_metric_definition", "task_metric_binding", "task_metric_fact",
            "task_analytics_dashboard", "task_analytics_widget", "task_metric_goal", "task_relation",
            "task_automation_rule", "task_automation_execution", "task_analytics_subscription",
            "task_notification_delivery"
        );
        taskTables.forEach(table -> assertTrue(tableExists(table), table + " must exist after OB baseline install"));

        assertEquals(3, count("SELECT COUNT(*) FROM task_template WHERE tenant_id = 'default' AND builtin = 1 AND status = 'published'"));
        assertEquals(1, count("SELECT COUNT(*) FROM task_template WHERE tenant_id = 'default' AND code = 'daily_work_report'"));
        assertEquals(1, count("""
            SELECT COUNT(*) FROM task_plan plan
            JOIN task_template_version version ON version.id = plan.template_version_id
            JOIN task_template template ON template.id = version.template_id
            WHERE plan.tenant_id = 'default' AND plan.status = 'active'
              AND plan.generation_mode = 'per_user' AND template.code = 'daily_work_report'
            """));
        assertEquals(7, count("""
            SELECT COUNT(*) FROM sys_resource
            WHERE code IN ('task_template','task_plan','task','task_analytics','approval','work_item','calendar_settings')
            """));
        assertEquals(1, count("SELECT COUNT(*) FROM sys_permission WHERE code = 'workflow:approve'"));

        List<String> removedTables = List.of(
            "daily_report", "daily_report_approval", "ops_schedule_rule", "ops_schedule_task",
            "ops_schedule_task_participant", "ops_schedule_checklist_item", "ops_schedule_task_log",
            "ops_schedule_task_link", "ops_schedule_notification_log", "ops_schedule_template"
        );
        removedTables.forEach(table -> assertFalse(tableExists(table), table + " must not survive the terminal schema"));
        assertEquals(0, count("SELECT COUNT(*) FROM sys_permission WHERE code LIKE 'daily_report:%' OR code LIKE 'ops_calendar:%'"));
        assertEquals(0, count("SELECT COUNT(*) FROM sys_resource WHERE code IN ('daily_report', 'ops_calendar')"));

        assertNoColumns("ops_duty_roster", "created_at", "created_by", "deleted_at", "deleted_by");
        assertNoColumns("ops_holiday_calendar", "created_at", "created_by", "deleted_at", "deleted_by");
        assertNoColumns("task_metric_goal", "is_deleted", "deleted_at", "deleted_by", "created_by", "updated_by", "created_at", "updated_at");
        assertNoColumns("task_metric_definition", "created_by", "updated_by", "is_deleted", "deleted_at", "deleted_by");
        assertNoColumns("task_metric_binding", "created_by", "created_at");
        assertNoColumns("task_relation", "created_by");
        assertNoColumns("task_automation_rule", "lock_version", "created_by", "is_deleted", "deleted_at", "deleted_by");
        assertNoColumns("task_analytics_subscription", "created_by", "updated_by", "is_deleted", "deleted_at", "deleted_by");
        assertNoColumns("task_analytics_widget", "created_at");

        List<String> preservedNonTaskTables = List.of(
            "ai_call_log", "sys_user_role", "wiki_space_acl", "wiki_page_acl", "shared_folder_acl",
            "authorization_migration_run", "authorization_migration_exception", "authorization_migration_lineage",
            "authorization_account_rollout", "authorization_decision_diff", "authorization_tenant_cutover",
            "app_advisory_lock"
        );
        preservedNonTaskTables.forEach(table -> assertTrue(tableExists(table),
            table + " must exist in terminal OB schema"));
        assertColumns("notification_message", "is_deleted", "deleted_at", "deleted_by", "updated_at", "created_by", "updated_by");
        assertColumns("backup_record", "backup_type", "is_deleted", "deleted_at", "deleted_by", "updated_at", "updated_by");
        assertColumns("sys_config", "description");
        assertColumns("cmdb_alert", "raw_labels");
        assertColumns("task_metric_binding", "ratio_component");
        assertColumns("task_metric_fact", "denominator_field_fact_id");
        assertTrue(indexExists("uq_task_metric_binding_ratio_component"));

        List.of("ci_spatial_layout", "ci_spatial_layout_version", "ci_spatial_binding",
                "ci_spatial_asset", "ci_spatial_version_asset")
            .forEach(table -> assertTrue(tableExists(table), table + " must exist"));
        assertEquals(1, count("SELECT COUNT(*) FROM sys_resource WHERE code = 'cmdb_spatial'"));
        assertEquals(5, count("SELECT COUNT(*) FROM sys_permission WHERE code LIKE 'cmdb_spatial:%'"));

        List.of("sos_report", "sos_field_mapping", "sos_cmdb_request", "sos_upload_session")
            .forEach(table -> assertTrue(tableExists(table), table + " must exist"));
        assertEquals(1, count("SELECT COUNT(*) FROM sys_resource WHERE code = 'sos_report'"));
        assertEquals(6, count("SELECT COUNT(*) FROM sys_permission WHERE code LIKE 'sos_report:%'"));
        assertTrue(indexExists("uq_sos_cmdb_request_pending"));
        assertTrue(tableExists("approval_participant"), "approval_participant must exist");
        assertColumns("approval_participant", "tenant_id", "business_type", "business_id", "user_id", "roles",
            "first_round_id", "created_at", "updated_at");
        assertTrue(indexExists("uq_approval_participant"));
        assertTrue(indexExists("idx_approval_participant_user"));
        assertTrue(indexExists("idx_task_automation_rule_active"));
        assertTrue(indexExists("idx_task_analytics_subscription_due"));
        assertTrue(indexExists("idx_notification_user_unread"));
        assertTrue(indexExists("uq_task_notification_delivery_dedupe"));
        assertTrue(indexExists("uq_task_metric_definition_code"));
        assertEquals(40, count("SELECT COUNT(*) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = DATABASE()"));
        assertEquals(2, count("SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = DATABASE() AND ROUTINE_TYPE = 'PROCEDURE'"));
    }

    private static void assertNoColumns(String table, String... columns) {
        String placeholders = List.of(columns).stream().map(c -> "?").collect(Collectors.joining(","));
        Object[] args = new Object[columns.length + 1];
        args[0] = table;
        System.arraycopy(columns, 0, args, 1, columns.length);
        assertEquals(0, count(
            "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND LOWER(TABLE_NAME) = ? AND LOWER(COLUMN_NAME) IN (" + placeholders + ")",
            args));
    }

    private static void assertColumns(String table, String... columns) {
        String placeholders = List.of(columns).stream().map(c -> "?").collect(Collectors.joining(","));
        Object[] args = new Object[columns.length + 1];
        args[0] = table;
        System.arraycopy(columns, 0, args, 1, columns.length);
        assertEquals(columns.length, count(
            "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND LOWER(TABLE_NAME) = ? AND LOWER(COLUMN_NAME) IN (" + placeholders + ")",
            args));
    }

    private static boolean tableExists(String tableName) {
        return count("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND LOWER(TABLE_NAME) = ?",
            tableName.toLowerCase()) == 1;
    }

    private static boolean indexExists(String indexName) {
        return count("SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND LOWER(INDEX_NAME) = ?",
            indexName.toLowerCase()) > 0;
    }

    private static int count(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, Integer.class, args);
    }
}
