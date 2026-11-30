package com.cwgsyw.platform.module.cmdb.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.cwgsyw.platform.module.cmdb.entity.CiInstanceRel;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface CiInstanceRelMapper extends BaseMapper<CiInstanceRel> {

    /**
     * Recursive CTE for topology traversal (BFS).
     * Returns all relation edges reachable within the configured depth from the
     * root instance.
     *
     * NOTE: Each MyBatis parameter binding appears EXACTLY ONCE in the SQL.
     * The three bound values are funneled through a `params` CTE and referenced
     * by alias thereafter. This is required because the PostgreSQL JDBC driver
     * (42.7.x) miscounts JDBC placeholders when the same named parameter is
     * reused inside a recursive CTE, producing
     * "No value specified for parameter N". See CiInstanceRelMapperTest for the
     * regression guard enforcing this invariant.
     */
    @Select("""
        WITH RECURSIVE
        params AS (
            SELECT CAST(#{rootId} AS SIGNED) AS p_root_id,
                   #{tenantId} AS p_tenant_id,
                   CAST(#{maxDepth} AS SIGNED) AS p_max_depth
        ),
        topo AS (
            SELECT r.id, r.src_id, r.dst_id, r.def_id, 0 AS depth,
                   CASE WHEN r.src_id = p.p_root_id THEN r.dst_id ELSE r.src_id END AS current_id,
                   CAST(CONCAT(',', p.p_root_id, ',', CASE WHEN r.src_id = p.p_root_id THEN r.dst_id ELSE r.src_id END, ',') AS CHAR(4000)) AS visited_ids
            FROM ci_instance_rel r
            INNER JOIN params p ON 1 = 1
            WHERE (r.src_id = p.p_root_id OR r.dst_id = p.p_root_id)
              AND r.is_deleted = 0
              AND r.tenant_id = p.p_tenant_id
            UNION ALL
            SELECT r.id, r.src_id, r.dst_id, r.def_id, t.depth + 1,
                   CASE WHEN r.src_id = t.current_id THEN r.dst_id ELSE r.src_id END AS current_id,
                   CONCAT(t.visited_ids, CASE WHEN r.src_id = t.current_id THEN r.dst_id ELSE r.src_id END, ',') AS visited_ids
            FROM ci_instance_rel r
            INNER JOIN topo t ON (r.src_id = t.current_id OR r.dst_id = t.current_id)
            INNER JOIN params p ON 1 = 1
            WHERE t.depth < p.p_max_depth
              AND r.is_deleted = 0
              AND r.tenant_id = p.p_tenant_id
              AND LOCATE(CONCAT(',', CASE WHEN r.src_id = t.current_id THEN r.dst_id ELSE r.src_id END, ','), t.visited_ids) = 0
        )
        SELECT DISTINCT id, src_id AS srcInstanceId, dst_id AS dstInstanceId, def_id AS defId
        FROM topo
        """)
    List<CiInstanceRel> findTopologyEdges(@Param("rootId") Long rootInstanceId,
                                          @Param("tenantId") String tenantId,
                                          @Param("maxDepth") int maxDepth);

    @Select("""
        SELECT
          COALESCE(SUM(CASE WHEN COALESCE(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.node_role')), 'worker') = 'worker' THEN 1 ELSE 0 END), 0) AS worker_count,
          COALESCE(SUM(CASE WHEN COALESCE(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.node_role')), 'worker') = 'worker'
                             AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.scheduling_state')), 'schedulable') = 'schedulable' THEN 1 ELSE 0 END), 0) AS schedulable_worker_count,
          COALESCE(SUM(CASE WHEN COALESCE(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.node_role')), 'worker') = 'worker'
                            THEN CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.cpu_cores')), '') AS SIGNED) ELSE 0 END), 0) AS worker_cpu_cores,
          COALESCE(SUM(CASE WHEN COALESCE(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.node_role')), 'worker') = 'worker'
                            THEN CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(h.attrs, '$.mem_gb')), '') AS SIGNED) ELSE 0 END), 0) AS worker_memory_gb
        FROM ci_instance_rel r
        JOIN ci_association_def d ON d.def_id = r.def_id AND d.is_deleted = 0
        JOIN ci_instance h ON h.id = r.src_id AND h.is_deleted = 0
        WHERE r.dst_id = #{poolId}
          AND r.tenant_id = #{tenantId}
          AND r.is_deleted = 0
          AND d.def_id = 'host_belong_resource_pool'
        """)
    java.util.Map<String, Object> aggregateResourcePoolWorkers(@Param("poolId") Long poolId,
                                                               @Param("tenantId") String tenantId);

    @Select("""
        SELECT i.id                                                                            AS id,
               i.model_id                                                                      AS modelId,
               i.name                                                                          AS name,
               i.status                                                                        AS status,
               m.color                                                                         AS modelColor,
               m.display_name                                                                  AS modelName,
               CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(i.attrs, '$.u_start')), '') AS SIGNED)    AS uStart,
               CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(i.attrs, '$.u_end')), '') AS SIGNED)      AS uEnd,
               JSON_UNQUOTE(JSON_EXTRACT(i.attrs, '$.asset_no'))                               AS assetNo,
               JSON_UNQUOTE(JSON_EXTRACT(i.attrs, '$.inner_ip'))                               AS innerIp,
               JSON_UNQUOTE(JSON_EXTRACT(i.attrs, '$.sn'))                                     AS sn
        FROM ci_instance_rel r
        JOIN ci_instance i ON i.id = r.dst_id AND i.is_deleted = 0
        JOIN ci_model m ON m.tenant_id = r.tenant_id AND m.model_id = i.model_id AND m.is_deleted = 0
        WHERE r.src_id = #{rackId}
          AND r.tenant_id = #{tenantId}
          AND r.is_deleted = 0
          AND r.def_id LIKE 'rack_contains_%'
        ORDER BY (uStart IS NULL) ASC, uStart ASC, i.name
        """)
    List<com.cwgsyw.platform.module.cmdb.dto.rack.RackMemberRow> findRackMembers(
            @Param("rackId") Long rackId, @Param("tenantId") String tenantId);
}
