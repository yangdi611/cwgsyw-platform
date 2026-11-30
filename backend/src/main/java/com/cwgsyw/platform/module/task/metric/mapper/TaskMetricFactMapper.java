package com.cwgsyw.platform.module.task.metric.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.cwgsyw.platform.module.task.metric.entity.TaskMetricFact;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface TaskMetricFactMapper extends BaseMapper<TaskMetricFact> {
    @Update("UPDATE task_metric_fact SET effective=0, invalidated_at=#{now} " +
        "WHERE tenant_id=#{tenantId} AND task_id=#{taskId} AND effective=1")
    int deactivateTaskFacts(@Param("tenantId") String tenantId, @Param("taskId") Long taskId,
                            @Param("now") LocalDateTime now);

    @Select("""
        SELECT * FROM task_metric_fact
         WHERE tenant_id = #{tenantId}
           AND submission_id = #{submissionId}
           AND effective = 0
         FOR UPDATE
        """)
    List<TaskMetricFact> selectInactiveSubmissionFactsForUpdate(@Param("tenantId") String tenantId,
                                                                @Param("submissionId") Long submissionId);

    @Update("""
        UPDATE task_metric_fact
           SET effective = 1, invalidated_at = NULL
         WHERE tenant_id = #{tenantId}
           AND submission_id = #{submissionId}
           AND effective = 0
        """)
    int markSubmissionFactsActive(@Param("tenantId") String tenantId,
                                  @Param("submissionId") Long submissionId);

    default List<TaskMetricFact> activateSubmissionFacts(String tenantId, Long submissionId, LocalDateTime now) {
        List<TaskMetricFact> facts = selectInactiveSubmissionFactsForUpdate(tenantId, submissionId);
        if (facts.isEmpty()) {
            return facts;
        }
        markSubmissionFactsActive(tenantId, submissionId);
        for (TaskMetricFact fact : facts) {
            fact.setEffective(true);
            fact.setInvalidatedAt(null);
        }
        return facts;
    }
}
