package com.cwgsyw.platform.module.cmdb.spatial.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Batched spatial runtime queries. None of these write or change legacy CMDB semantics. */
@Mapper
public interface SpatialRuntimeMapper {
    @Select("""
        SELECT room.id AS `roomInstanceId`, room.name, layout.id AS `layoutId`
        FROM ci_instance room
        LEFT JOIN ci_spatial_layout layout ON layout.tenant_id = room.tenant_id
            AND layout.room_instance_id = room.id AND layout.is_deleted = 0 AND layout.status = 'ACTIVE'
        WHERE room.tenant_id = #{tenantId} AND room.model_id = 'idc_room' AND room.is_deleted = 0
          AND (#{keyword} = '' OR LOWER(room.name) LIKE CONCAT('%', LOWER(#{keyword}), '%'))
          AND (NOT #{configured} OR layout.id IS NOT NULL)
        ORDER BY room.name, room.id
        LIMIT #{size} OFFSET #{offset}
        """)
    List<Map<String, Object>> listRooms(@Param("tenantId") String tenantId, @Param("keyword") String keyword,
                                         @Param("configured") boolean configured, @Param("size") int size, @Param("offset") int offset);

    @Select("""
        SELECT rack.id AS `ciInstanceId`, rack.name, rack.model_id AS `modelId`, rack.status,
               EXISTS (SELECT 1 FROM ci_spatial_binding b
                       WHERE b.layout_version_id = layout.draft_version_id AND b.ci_instance_id = rack.id) AS `bound`
        FROM ci_spatial_layout layout
        JOIN ci_instance_rel rel ON rel.tenant_id = layout.tenant_id AND rel.is_deleted = 0
            AND rel.src_id = layout.room_instance_id AND rel.def_id = 'room_contains_rack'
        JOIN ci_instance rack ON rack.id = rel.dst_id AND rack.tenant_id = layout.tenant_id AND rack.is_deleted = 0
        WHERE layout.id = #{layoutId} AND layout.tenant_id = #{tenantId} AND layout.is_deleted = 0
          AND rack.model_id = 'rack' AND (#{keyword} = '' OR LOWER(rack.name) LIKE CONCAT('%', LOWER(#{keyword}), '%'))
        ORDER BY rack.name, rack.id LIMIT #{size} OFFSET #{offset}
        """)
    List<Map<String, Object>> rackCandidates(@Param("layoutId") Long layoutId, @Param("tenantId") String tenantId,
                                              @Param("keyword") String keyword, @Param("size") int size, @Param("offset") int offset);

    @Select("""
        SELECT ci.id AS `ciInstanceId`, ci.name, ci.model_id AS `modelId`, ci.status,
               EXISTS (SELECT 1 FROM ci_spatial_binding b
                       WHERE b.layout_version_id = layout.draft_version_id AND b.ci_instance_id = ci.id) AS `bound`
        FROM ci_spatial_layout layout
        JOIN ci_instance ci ON ci.tenant_id = layout.tenant_id AND ci.is_deleted = 0
        WHERE layout.id = #{layoutId} AND layout.tenant_id = #{tenantId} AND layout.is_deleted = 0
          AND ci.id <> layout.room_instance_id AND ci.model_id <> 'rack'
          AND (#{modelId} = '' OR ci.model_id = #{modelId})
          AND (#{keyword} = '' OR LOWER(ci.name) LIKE CONCAT('%', LOWER(#{keyword}), '%'))
        ORDER BY ci.name, ci.id LIMIT #{size} OFFSET #{offset}
        """)
    List<Map<String, Object>> facilityCandidates(@Param("layoutId") Long layoutId, @Param("tenantId") String tenantId,
                                                  @Param("keyword") String keyword, @Param("modelId") String modelId,
                                                  @Param("size") int size, @Param("offset") int offset);

    @Select("""
        SELECT b.element_id AS `elementId`, ci.id AS `ciInstanceId`, ci.name AS `ciName`, ci.model_id AS `ciModelId`, ci.status AS `ciStatus`,
               COALESCE(alerts.active_alert_count, 0) AS `activeAlertCount`,
               CASE alerts.min_severity_rank WHEN 1 THEN 'critical' WHEN 2 THEN 'warning' WHEN 3 THEN 'info' ELSE NULL END AS `highestSeverity`,
               COALESCE(CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(ci.attrs, '$.rack_height_u')), '') AS SIGNED), 42) AS `heightU`,
               COALESCE(members.used_u, 0) AS `usedU`, COALESCE(members.device_count, 0) AS `deviceCount`
        FROM ci_spatial_layout layout
        JOIN ci_spatial_binding b ON b.layout_version_id = layout.published_version_id AND b.tenant_id = layout.tenant_id
        LEFT JOIN ci_instance ci ON ci.id = b.ci_instance_id AND ci.tenant_id = b.tenant_id AND ci.is_deleted = 0
        LEFT JOIN (
            SELECT alert.tenant_id, alert.ci_instance_id,
                   COUNT(*) AS active_alert_count,
                   MIN(CASE alert.severity WHEN 'critical' THEN 1 WHEN 'warning' THEN 2 ELSE 3 END) AS min_severity_rank
            FROM cmdb_alert alert
            WHERE alert.is_deleted = 0 AND alert.status = 'firing'
            GROUP BY alert.tenant_id, alert.ci_instance_id
        ) alerts ON alerts.tenant_id = b.tenant_id AND alerts.ci_instance_id = b.ci_instance_id
        LEFT JOIN (
            SELECT rel.tenant_id, rel.src_id,
                   COUNT(*) AS device_count,
                   COALESCE(SUM(GREATEST(0,
                       LEAST(COALESCE(CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(rack.attrs, '$.rack_height_u')), '') AS SIGNED), 42),
                             COALESCE(CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(member.attrs, '$.u_end')), '') AS SIGNED),
                                      COALESCE(CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(rack.attrs, '$.rack_height_u')), '') AS SIGNED), 42)))
                       - GREATEST(1, COALESCE(CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(member.attrs, '$.u_start')), '') AS SIGNED), 1)) + 1)), 0) AS used_u
            FROM ci_instance_rel rel
            JOIN ci_instance rack ON rack.id = rel.src_id AND rack.tenant_id = rel.tenant_id AND rack.is_deleted = 0
            JOIN ci_instance member ON member.id = rel.dst_id AND member.tenant_id = rel.tenant_id AND member.is_deleted = 0
            WHERE rel.is_deleted = 0 AND rel.def_id LIKE 'rack_contains_%'
            GROUP BY rel.tenant_id, rel.src_id
        ) members ON b.element_type = 'RACK_SLOT' AND members.tenant_id = b.tenant_id AND members.src_id = b.ci_instance_id
        WHERE layout.id = #{layoutId} AND layout.tenant_id = #{tenantId} AND layout.is_deleted = 0
          AND layout.published_version_id IS NOT NULL
        """)
    List<Map<String, Object>> runtimeRows(@Param("layoutId") Long layoutId, @Param("tenantId") String tenantId);

    @Select("""
        SELECT DISTINCT room.id AS `roomInstanceId`, room.name AS `roomName`, layout.id AS `layoutId`,
               layout.published_version_id AS `publishedVersionId`, binding.element_id AS `elementId`,
               target.id AS `targetCiInstanceId`, target.name AS `targetCiName`, target.model_id AS `targetModelId`,
               rack.id AS `rackCiInstanceId`, rack.name AS `rackName`, binding.display_name_snapshot AS `snapshotName`
        FROM ci_spatial_layout layout
        JOIN ci_instance room ON room.id = layout.room_instance_id AND room.tenant_id = layout.tenant_id AND room.is_deleted = 0
        JOIN ci_spatial_binding binding ON binding.layout_version_id = layout.published_version_id AND binding.tenant_id = layout.tenant_id
        JOIN ci_instance rack ON rack.id = binding.ci_instance_id AND rack.tenant_id = binding.tenant_id AND rack.is_deleted = 0
        LEFT JOIN ci_instance_rel rel ON rel.tenant_id = layout.tenant_id AND rel.is_deleted = 0
            AND rel.src_id = rack.id AND rel.def_id LIKE 'rack_contains_%'
        LEFT JOIN ci_instance target ON target.id = COALESCE(CASE WHEN rack.id = #{ciId} THEN rack.id ELSE rel.dst_id END, rack.id)
            AND target.tenant_id = layout.tenant_id AND target.is_deleted = 0
        WHERE layout.tenant_id = #{tenantId} AND layout.status = 'ACTIVE' AND layout.is_deleted = 0
          AND layout.published_version_id IS NOT NULL
          AND (rack.id = #{ciId} OR rel.dst_id = #{ciId})
        """)
    List<Map<String, Object>> locateByCi(@Param("ciId") Long ciId, @Param("tenantId") String tenantId);

    @Select("""
        SELECT room.id AS `roomInstanceId`, room.name AS `roomName`, layout.id AS `layoutId`,
               layout.published_version_id AS `publishedVersionId`, binding.element_id AS `elementId`,
               COALESCE(target.id, rack.id) AS `targetCiInstanceId`, COALESCE(target.name, rack.name) AS `targetCiName`,
               COALESCE(target.model_id, rack.model_id) AS `targetModelId`,
               rack.id AS `rackCiInstanceId`, rack.name AS `rackName`
        FROM ci_spatial_layout layout
        JOIN ci_instance room ON room.id = layout.room_instance_id AND room.tenant_id = layout.tenant_id AND room.is_deleted = 0
        JOIN ci_spatial_binding binding ON binding.layout_version_id = layout.published_version_id AND binding.tenant_id = layout.tenant_id
        JOIN ci_instance rack ON rack.id = binding.ci_instance_id AND rack.tenant_id = binding.tenant_id AND rack.is_deleted = 0
        LEFT JOIN ci_instance_rel rel ON rel.tenant_id = layout.tenant_id AND rel.is_deleted = 0
            AND rel.src_id = rack.id AND rel.def_id LIKE 'rack_contains_%'
        LEFT JOIN ci_instance target ON target.id = rel.dst_id AND target.tenant_id = layout.tenant_id AND target.is_deleted = 0
        WHERE layout.tenant_id = #{tenantId} AND layout.status = 'ACTIVE' AND layout.is_deleted = 0
          AND layout.published_version_id IS NOT NULL
          AND (LOWER(rack.name) LIKE CONCAT('%', LOWER(#{keyword}), '%')
               OR LOWER(COALESCE(target.name, '')) LIKE CONCAT('%', LOWER(#{keyword}), '%')
               OR LOWER(COALESCE(CAST(target.attrs AS CHAR), '')) LIKE CONCAT('%', LOWER(#{keyword}), '%'))
        ORDER BY room.name, rack.name, (target.name IS NOT NULL) ASC, target.name ASC LIMIT #{size}
        """)
    List<Map<String, Object>> locateByKeyword(@Param("keyword") String keyword, @Param("tenantId") String tenantId,
                                                @Param("size") int size);
}
