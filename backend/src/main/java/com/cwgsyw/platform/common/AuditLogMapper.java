package com.cwgsyw.platform.common;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.cwgsyw.platform.common.entity.AuditLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

@Mapper
public interface AuditLogMapper extends BaseMapper<AuditLog> {

    @Select("""
        <script>
        SELECT * FROM audit_log
        WHERE tenant_id = #{tenantId}
          <if test='module != null and module != ""'>AND module = #{module}</if>
          <if test='action != null and action != ""'>AND action = #{action}</if>
          <if test='operatorId != null'>AND operator_id = #{operatorId}</if>
          <if test='keyword != null and keyword != ""'>
            AND (LOWER(remark) LIKE CONCAT('%', LOWER(#{keyword}), '%')
              OR LOWER(target_type) LIKE CONCAT('%', LOWER(#{keyword}), '%')
              OR CAST(target_id AS CHAR) LIKE CONCAT('%', #{keyword}, '%'))
          </if>
          <if test='startDate != null and startDate != ""'>AND created_at &gt;= CAST(#{startDate} AS DATETIME)</if>
          <if test='endDate != null and endDate != ""'>AND created_at &lt; DATE_ADD(CAST(#{endDate} AS DATE), INTERVAL 1 DAY)</if>
        ORDER BY created_at DESC
        </script>
        """)
    Page<AuditLog> queryPage(Page<AuditLog> page,
                              @Param("tenantId")   String tenantId,
                              @Param("module")     String module,
                              @Param("action")     String action,
                              @Param("operatorId") Long operatorId,
                              @Param("keyword")    String keyword,
                              @Param("startDate")  String startDate,
                              @Param("endDate")    String endDate);

    @Select("""
        SELECT * FROM audit_log
        WHERE tenant_id = #{tenantId}
          AND module = 'cmdb'
          AND target_type = 'ci_instance'
          AND target_id = #{instanceId}
        ORDER BY created_at DESC
        """)
    Page<AuditLog> queryInstanceHistoryPage(Page<AuditLog> page,
                                             @Param("tenantId") String tenantId,
                                             @Param("instanceId") Long instanceId);

    @Select("""
        <script>
        SELECT al.* FROM audit_log al
        WHERE al.tenant_id = #{tenantId}
          AND al.module = 'cmdb'
          <if test='targetTypes != null and !targetTypes.isEmpty()'>
            AND al.target_type IN
            <foreach collection='targetTypes' item='t' open='(' separator=',' close=')'>
              #{t}
            </foreach>
          </if>
          <if test='targetId != null'>AND al.target_id = #{targetId}</if>
          <if test='action != null'>AND al.action = #{action}</if>
          <if test='operatorId != null'>AND al.operator_id = #{operatorId}</if>
          <if test='fromDate != null'>AND al.created_at &gt; CAST(#{fromDate} AS DATETIME)</if>
          <if test='toDate != null'>AND al.created_at &lt; CAST(#{toDate} AS DATETIME)</if>
        ORDER BY al.created_at DESC
        </script>
        """)
    Page<AuditLog> queryChanges(Page<AuditLog> page,
                                @Param("tenantId")   String tenantId,
                                @Param("targetTypes") List<String> targetTypes,
                                @Param("targetId")   Long targetId,
                                @Param("action")     String action,
                                @Param("operatorId") Long operatorId,
                                @Param("fromDate")   String fromDate,
                                @Param("toDate")     String toDate);

    @Select("""
        <script>
        SELECT al.* FROM audit_log al
        WHERE al.tenant_id = #{tenantId}
          AND al.module = 'cmdb'
          <if test='targetTypes != null and !targetTypes.isEmpty()'>
            AND al.target_type IN
            <foreach collection='targetTypes' item='t' open='(' separator=',' close=')'>
              #{t}
            </foreach>
          </if>
          <if test='fromDate != null'>AND al.created_at &gt;= CAST(#{fromDate} AS DATETIME)</if>
        ORDER BY al.created_at DESC
        </script>
        """)
    List<AuditLog> queryChangesList(@Param("tenantId")    String tenantId,
                                     @Param("targetTypes") List<String> targetTypes,
                                     @Param("fromDate")    String fromDate);

    @Select("""
        <script>
        SELECT DATE(created_at) AS dt, action, COUNT(*) AS cnt
        FROM audit_log
        WHERE module = 'cmdb' AND target_type = 'ci_instance'
          AND tenant_id = #{tenantId}
          AND created_at &gt;= CAST(#{fromDate} AS DATETIME)
          AND created_at &lt; CAST(#{toDate} AS DATETIME)
          <if test='modelId != null'>
            AND target_id IN (SELECT id FROM ci_instance WHERE model_id = #{modelId} AND tenant_id = #{tenantId})
          </if>
        GROUP BY DATE(created_at), action
        ORDER BY dt
        </script>
        """)
    List<Map<String, Object>> queryDailyBreakdown(@Param("tenantId") String tenantId,
                                                   @Param("fromDate") String fromDate,
                                                   @Param("toDate")   String toDate,
                                                   @Param("modelId")  String modelId);

    @Select("""
        <script>
        SELECT target_id, COUNT(*) AS cnt
        FROM audit_log
        WHERE module = 'cmdb' AND target_type = 'ci_instance'
          AND tenant_id = #{tenantId}
          AND created_at &gt;= CAST(#{fromDate} AS DATETIME)
          <if test='modelId != null'>
            AND target_id IN (SELECT id FROM ci_instance WHERE model_id = #{modelId} AND tenant_id = #{tenantId})
          </if>
        GROUP BY target_id
        ORDER BY cnt DESC
        LIMIT 10
        </script>
        """)
    List<Map<String, Object>> queryTopChangedInstances(@Param("tenantId") String tenantId,
                                                        @Param("fromDate") String fromDate,
                                                        @Param("modelId")  String modelId);
}
