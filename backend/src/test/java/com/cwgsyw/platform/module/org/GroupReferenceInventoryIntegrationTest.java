package com.cwgsyw.platform.module.org;

import com.cwgsyw.platform.support.OceanBaseTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GroupReferenceInventoryIntegrationTest {
    private static String dbName;
    private static JdbcTemplate jdbcTemplate;
    private static GroupReferenceInventoryService inventoryService;

    @BeforeAll
    static void prepareSchema() {
        dbName = OceanBaseTestSupport.createAndMigrateDatabase("it_grp_inv");
        jdbcTemplate = new JdbcTemplate(OceanBaseTestSupport.dataSource(dbName));
        createFlowableInventorySources();
        inventoryService = new GroupReferenceInventoryService(jdbcTemplate);
    }

    @AfterAll
    static void tearDown() {
        OceanBaseTestSupport.dropDatabaseQuietly(dbName);
    }

    @Test
    void realCatalogMatchesVersionedRegistry() {
        GroupReferenceInventoryService.InventoryAudit audit = inventoryService.auditInventory();

        assertTrue(audit.clean(), audit.errors().toString());
        assertEquals(GroupReferenceRegistry.VERSION, audit.registryVersion());
        assertTrue(audit.errors().isEmpty());
    }

    @Test
    void rosterAndFlowableVariablesAreCounted() {
        String tenantId = "registry_" + System.nanoTime();
        long groupId = OceanBaseTestSupport.insertAndReturnId(jdbcTemplate, """
            INSERT INTO sys_group (tenant_id, code, name, group_type, is_builtin)
            VALUES (?, ?, 'Registry Group', 'business', 0)
            """, tenantId, "registry_" + System.nanoTime());
        long userId = OceanBaseTestSupport.insertAndReturnId(jdbcTemplate, """
            INSERT INTO sys_user (tenant_id, username, password, status)
            VALUES (?, ?, 'hash', 1)
            """, tenantId, "registry_user_" + System.nanoTime());
        jdbcTemplate.update("""
            INSERT INTO ops_duty_roster
                (tenant_id, duty_date, shift_name, assignee_id, group_id)
            VALUES (?, CURRENT_DATE, 'day', ?, ?)
            """, tenantId, userId, groupId);
        jdbcTemplate.update("""
            INSERT INTO act_ru_variable (name_, text_, text2_)
            VALUES ('submitterGroupToken', ?, NULL)
            """, "group_" + groupId);
        jdbcTemplate.update("""
            INSERT INTO act_hi_detail (name_, text_, text2_)
            VALUES ('groupId', ?, NULL)
            """, String.valueOf(groupId));

        GroupReferenceInventoryService.ReferenceSnapshot archive =
            inventoryService.snapshotForArchive(tenantId, groupId);
        GroupReferenceInventoryService.ReferenceSnapshot purge =
            inventoryService.snapshotForPurge(tenantId, groupId);

        assertEquals(1L, archive.activeCounts().get("currentFutureRosters"));
        assertEquals(1L, archive.activeCounts().get("runningWorkflowVariables"));
        assertEquals(1L, purge.historicalCounts().get("workflowHistoryDetails"));
        assertTrue(archive.blockers().stream()
            .anyMatch(blocker -> "GROUP_CURRENT_FUTURE_ROSTERS".equals(blocker.reasonCode())));
        assertFalse(purge.blockers().isEmpty());
    }

    private static void createFlowableInventorySources() {
        Map<String, String> tables = Map.of(
            "act_ru_identitylink", "group_id_ VARCHAR(255)",
            "act_hi_identitylink", "group_id_ VARCHAR(255)",
            "act_id_membership", "group_id_ VARCHAR(255)",
            "act_id_priv_mapping", "group_id_ VARCHAR(255)",
            "act_ru_variable", "name_ VARCHAR(255), text_ VARCHAR(4000), text2_ VARCHAR(4000)",
            "act_hi_varinst", "name_ VARCHAR(255), text_ VARCHAR(4000), text2_ VARCHAR(4000)",
            "act_hi_detail", "name_ VARCHAR(255), text_ VARCHAR(4000), text2_ VARCHAR(4000)"
        );
        tables.forEach((table, columns) ->
            jdbcTemplate.execute("CREATE TABLE " + table + " (" + columns + ")"));
    }
}
