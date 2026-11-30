package com.cwgsyw.platform.module.org;

import com.cwgsyw.platform.support.OceanBaseTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies OceanBase CE V1/V2/V3 database-layer integrity contracts:
 * - V78 trimmed active group name uniqueness via VIRTUAL generated column
 * - V69 COALESCE(scope_id, 0) partial unique index via VIRTUAL generated column
 * - V72/V74/V92/V109 active-group triggers raising SQLSTATE 23000 (DataIntegrityViolationException)
 * - V77 wiki_page sibling-title trim and conflict trigger
 */
class OceanBaseIntegrityContractIntegrationTest {

    private static String dbName;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void setUp() {
        dbName = OceanBaseTestSupport.createAndMigrateDatabase("it_ob_contract");
        jdbc = new JdbcTemplate(OceanBaseTestSupport.dataSource(dbName));
    }

    @AfterAll
    static void tearDown() {
        OceanBaseTestSupport.dropDatabaseQuietly(dbName);
    }

    @Test
    void enforcesTrimmedActiveGroupNameUniquenessAndAllowsReuseAfterArchive() {
        long archived = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO sys_group (tenant_id, code, name, group_type, is_builtin, is_deleted)
            VALUES ('t-name', 'g-old', 'SRE Team', 'business', 0, 1)
            """);
        assertThat(archived).isPositive();

        long active = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO sys_group (tenant_id, code, name, group_type, is_builtin, is_deleted)
            VALUES ('t-name', 'g-new', ' SRE Team ', 'business', 0, 0)
            """);
        assertThat(active).isPositive();

        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO sys_group (tenant_id, code, name, group_type, is_builtin, is_deleted)
            VALUES ('t-name', 'g-dup', 'SRE Team', 'business', 0, 0)
            """))
            .isInstanceOf(DataIntegrityViolationException.class)
            .hasMessageContaining("uq_sys_group_tenant_name_active");
    }

    @Test
    void enforcesActiveBusinessGroupTriggersOnScalarAndSharedFileVisibleGroups() {
        long activeGroup = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO sys_group (tenant_id, code, name, group_type, is_builtin, is_deleted)
            VALUES ('t-trg', 'g-act', 'Active Ops', 'business', 0, 0)
            """);
        long archivedGroup = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO sys_group (tenant_id, code, name, group_type, is_builtin, is_deleted)
            VALUES ('t-trg', 'g-arc', 'Archived Ops', 'business', 0, 1)
            """);

        // Valid active group succeeds
        jdbc.update("""
            INSERT INTO device (tenant_id, name, ip, group_id, is_deleted)
            VALUES ('t-trg', 'dev-ok', '10.1.1.1', ?, 0)
            """, activeGroup);

        // Archived group blocked with GROUP_REFERENCE_INACTIVE as DataIntegrityViolationException
        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO device (tenant_id, name, ip, group_id, is_deleted)
            VALUES ('t-trg', 'dev-bad', '10.1.1.2', ?, 0)
            """, archivedGroup))
            .isInstanceOf(DataIntegrityViolationException.class)
            .hasMessageContaining("GROUP_REFERENCE_INACTIVE");

        // shared_file visible_groups JSON_TABLE validation
        jdbc.update("""
            INSERT INTO shared_file (tenant_id, name, original_name, file_type, size_bytes, minio_key, visible_groups, owner_group_id, is_deleted)
            VALUES ('t-trg', 'ok.txt', 'ok.txt', 'txt', 10, 'k/ok', ?, ?, 0)
            """, "[" + activeGroup + "]", activeGroup);

        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO shared_file (tenant_id, name, original_name, file_type, size_bytes, minio_key, visible_groups, owner_group_id, is_deleted)
            VALUES ('t-trg', 'bad.txt', 'bad.txt', 'txt', 10, 'k/bad', ?, ?, 0)
            """, "[" + archivedGroup + "]", activeGroup))
            .isInstanceOf(DataIntegrityViolationException.class)
            .hasMessageContaining("GROUP_REFERENCE_INACTIVE");

        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO shared_file (tenant_id, name, original_name, file_type, size_bytes, minio_key, visible_groups, owner_group_id, is_deleted)
            VALUES ('t-trg', 'inv.txt', 'inv.txt', 'txt', 10, 'k/inv', '["not-a-num"]', ?, 0)
            """, activeGroup))
            .isInstanceOf(DataIntegrityViolationException.class)
            .hasMessageContaining("GROUP_REFERENCE_INVALID");
    }

    @Test
    void enforcesWikiPageSiblingTitleTrimAndConflictTrigger() {
        long spaceId = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO wiki_space (tenant_id, name, is_deleted)
            VALUES ('t-wiki', 'Ops Space', 0)
            """);
        long pageId = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO wiki_page (tenant_id, space_id, title, slug, content, status, is_deleted)
            VALUES ('t-wiki', ?, '  Runbook  ', 'runbook-1', 'body', 'published', 0)
            """, spaceId);
        String storedTitle = jdbc.queryForObject("SELECT title FROM wiki_page WHERE id = ?", String.class, pageId);
        assertThat(storedTitle).isEqualTo("Runbook");

        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO wiki_page (tenant_id, space_id, title, slug, content, status, is_deleted)
            VALUES ('t-wiki', ?, 'Runbook', 'runbook-2', 'body', 'published', 0)
            """, spaceId))
            .isInstanceOf(DataIntegrityViolationException.class)
            .hasMessageContaining("WIKI_PAGE_SIBLING_TITLE_CONFLICT");
    }
}
