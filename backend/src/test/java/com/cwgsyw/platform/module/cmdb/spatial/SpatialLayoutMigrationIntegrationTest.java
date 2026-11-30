package com.cwgsyw.platform.module.cmdb.spatial;

import com.cwgsyw.platform.support.OceanBaseTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** OceanBase CE contract checks for spatial layout tables, virtual unique indexes, UUID CHAR(36), and FK protection. */
class SpatialLayoutMigrationIntegrationTest {
    private static String dbName;
    private static JdbcTemplate jdbc;
    private static long roomId;
    private static long rackId;
    private static long layoutId;
    private static long draftId;

    @BeforeAll
    static void migrateAndSeedCmdbFacts() {
        dbName = OceanBaseTestSupport.createAndMigrateDatabase("it_spatial_mig");
        jdbc = new JdbcTemplate(OceanBaseTestSupport.dataSource(dbName));
        roomId = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO ci_instance (tenant_id, model_id, name, status, attrs, is_deleted)
            VALUES ('spatial-test', 'idc_room', '308机房', 'online', '{}', 0)
            """);
        rackId = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO ci_instance (tenant_id, model_id, name, status, attrs, is_deleted)
            VALUES ('spatial-test', 'rack', 'F-01机柜', 'online', '{"rack_height_u":42}', 0)
            """);
        jdbc.update("""
            INSERT INTO ci_instance_rel (tenant_id, src_id, dst_id, def_id, metadata, is_deleted)
            VALUES ('spatial-test', ?, ?, 'room_contains_rack', '{}', 0)
            """, roomId, rackId);
        layoutId = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO ci_spatial_layout (tenant_id, room_instance_id, name, status, is_deleted)
            VALUES ('spatial-test', ?, '308布局', 'ACTIVE', 0)
            """, roomId);
        draftId = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO ci_spatial_layout_version
              (tenant_id, layout_id, state, revision, schema_version, document_json, document_checksum, element_count, created_by, updated_by)
            VALUES ('spatial-test', ?, 'DRAFT', 0, 1, '{"schemaVersion":1,"canvas":{"logicalWidth":1600,"logicalHeight":1000},"elements":[]}', REPEAT('0',64), 0, 1, 1)
            """, layoutId);
        jdbc.update("UPDATE ci_spatial_layout SET draft_version_id = ? WHERE id = ?", draftId, layoutId);
    }

    @AfterAll
    static void tearDown() {
        OceanBaseTestSupport.dropDatabaseQuietly(dbName);
    }

    @Test
    void rejectsSecondActiveLayoutButAllowsArchivedHistoryForTheSameRoom() {
        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO ci_spatial_layout (tenant_id, room_instance_id, name, status, is_deleted)
            VALUES ('spatial-test', ?, '重复布局', 'ACTIVE', 0)
            """, roomId)).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("UPDATE ci_spatial_layout SET status = 'ARCHIVED' WHERE id = ?", layoutId);
        assertEquals(1, jdbc.update("""
            INSERT INTO ci_spatial_layout (tenant_id, room_instance_id, name, status, is_deleted)
            VALUES ('spatial-test', ?, '308替代布局', 'ACTIVE', 0)
            """, roomId));
        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO ci_spatial_layout_version
              (tenant_id, layout_id, state, revision, schema_version, document_json, document_checksum, element_count, created_by, updated_by)
            VALUES ('spatial-test', ?, 'DRAFT', 0, 1, '{}', REPEAT('0',64), 0, 1, 1)
            """, layoutId)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void rejectsDuplicateBindingAndProtectsReferencedAsset() {
        long publishedId = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO ci_spatial_layout_version
              (tenant_id, layout_id, state, version_no, revision, schema_version, document_json, document_checksum, element_count,
               published_at, published_by, created_by, updated_by)
            VALUES ('spatial-test', ?, 'PUBLISHED', 1, 0, 1, '{}', REPEAT('1',64), 1, NOW(), 1, 1, 1)
            """, layoutId);
        jdbc.update("UPDATE ci_spatial_layout SET published_version_id = ? WHERE id = ?", publishedId, layoutId);
        jdbc.update("""
            INSERT INTO ci_spatial_binding
              (tenant_id, layout_id, layout_version_id, room_instance_id, element_id, element_type, ci_instance_id,
               ci_model_id_snapshot, display_name_snapshot, created_by)
            VALUES ('spatial-test', ?, ?, ?, '00000000-0000-0000-0000-000000000001', 'RACK_SLOT', ?, 'rack', 'F-01机柜', 1)
            """, layoutId, publishedId, roomId, rackId);
        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO ci_spatial_binding
              (tenant_id, layout_id, layout_version_id, room_instance_id, element_id, element_type, ci_instance_id,
               ci_model_id_snapshot, display_name_snapshot, created_by)
            VALUES ('spatial-test', ?, ?, ?, '00000000-0000-0000-0000-000000000002', 'RACK_SLOT', ?, 'rack', 'F-01机柜', 1)
            """, layoutId, publishedId, roomId, rackId)).isInstanceOf(DataIntegrityViolationException.class);

        long assetId = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO ci_spatial_asset
              (tenant_id, layout_id, asset_type, object_key, original_name, content_type, byte_size, sha256, pixel_width, pixel_height, is_deleted)
            VALUES ('spatial-test', ?, 'REFERENCE_IMAGE', 'cmdb-spatial/test/asset', 'room.png', 'image/png', 1, REPEAT('a',64), 1, 1, 0)
            """, layoutId);
        jdbc.update("""
            INSERT INTO ci_spatial_version_asset (tenant_id, layout_version_id, asset_id, `usage`, created_by)
            VALUES ('spatial-test', ?, ?, 'REFERENCE_BACKGROUND', 1)
            """, publishedId, assetId);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ci_spatial_version_asset WHERE asset_id = ?", Integer.class, assetId));
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ci_spatial_asset WHERE id = ?", assetId))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
