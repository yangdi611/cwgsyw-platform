package com.cwgsyw.platform.module.task.plan;

import com.cwgsyw.platform.support.OceanBaseTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class TaskPlanGenerationClaimIntegrationTest {
    private static String dbName;
    private static JdbcTemplate jdbc;
    private static long planId;

    @BeforeAll
    static void migrate() {
        dbName = OceanBaseTestSupport.createAndMigrateDatabase("it_plan_claim");
        jdbc = new JdbcTemplate(OceanBaseTestSupport.dataSource(dbName));
        Long versionId = jdbc.queryForObject("SELECT latest_version_id FROM task_template WHERE code = 'simple_task'", Long.class);
        planId = OceanBaseTestSupport.insertAndReturnId(jdbc, """
            INSERT INTO task_plan (tenant_id, name, template_version_id, schedule_type, schedule_config,
              generation_mode, assignment_rule, status)
            VALUES ('default', '并发测试', ?, 'daily', '{}', 'single', '{}', 'active')
            """, versionId);
    }

    @AfterAll
    static void tearDown() {
        OceanBaseTestSupport.dropDatabaseQuietly(dbName);
    }

    @Test
    void concurrentClaimCreatesOnlyOneGenerationRecord() throws Exception {
        int workers = 8;
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            calls.add(() -> {
                ready.countDown();
                start.await();
                return jdbc.update("""
                    INSERT IGNORE INTO task_plan_generation
                      (tenant_id, plan_id, occurrence_key, occurrence_at, subject_type, subject_id, status, attempt_count)
                    VALUES ('default', ?, '20260723090000:user:1', ?, 'user', 1, 'pending', 1)
                    """, planId, LocalDateTime.of(2026, 7, 23, 9, 0));
            });
        }
        try (var executor = Executors.newFixedThreadPool(workers)) {
            var futures = calls.stream().map(executor::submit).toList();
            ready.await();
            start.countDown();
            List<Integer> results = futures.stream().map(future -> {
                try { return future.get(); } catch (Exception exception) { throw new RuntimeException(exception); }
            }).toList();
            assertThat(results).containsExactlyInAnyOrder(1, 0, 0, 0, 0, 0, 0, 0);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM task_plan_generation WHERE plan_id = ?", Integer.class, planId)).isEqualTo(1);
    }
}
