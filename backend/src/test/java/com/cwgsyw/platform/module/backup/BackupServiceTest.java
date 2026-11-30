package com.cwgsyw.platform.module.backup;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BackupServiceTest {

    @Test
    void parsesMysqlAndOceanBaseUrlsWithDefaultPort2881() {
        BackupService service = new BackupService(null, null, null, null);
        ReflectionTestUtils.setField(service, "jdbcUrl",
            "jdbc:mysql://oceanbase:2881/cwgsyw_platform?useSSL=false&serverTimezone=UTC");

        assertThat(service.dbHost()).isEqualTo("oceanbase");
        assertThat(service.dbPort()).isEqualTo("2881");
        assertThat(service.dbName()).isEqualTo("cwgsyw_platform");

        ReflectionTestUtils.setField(service, "jdbcUrl", "jdbc:oceanbase://10.0.0.8/cwgsyw_ob");
        assertThat(service.dbHost()).isEqualTo("10.0.0.8");
        assertThat(service.dbPort()).isEqualTo("2881");
        assertThat(service.dbName()).isEqualTo("cwgsyw_ob");
    }

    @Test
    void buildsOceanBaseSafeMysqlDumpCommand() {
        List<String> cmd = BackupService.buildMysqlDumpCommand(
            "oceanbase", "2881", "root@cwgsyw#obcluster", "cwgsyw_platform", "/tmp/dump.sql");

        assertThat(cmd).contains(
            "/usr/bin/mysqldump",
            "-h", "oceanbase",
            "-P", "2881",
            "-u", "root@cwgsyw#obcluster",
            "--single-transaction",
            "--skip-lock-tables",
            "--skip-triggers",
            "--routines",
            "--set-gtid-purged=OFF",
            "--column-statistics=0",
            "--hex-blob",
            "--ignore-table=cwgsyw_platform.backup_record",
            "--result-file=/tmp/dump.sql",
            "cwgsyw_platform"
        );
    }

    @Test
    void extractsTriggerCreateStatementFromShowCreateTriggerRow() {
        String row = "trg_device_active_group_ins\tSTRICT_ALL_TABLES\tCREATE TRIGGER trg_device_active_group_ins BEFORE INSERT ON device FOR EACH ROW BEGIN END\tutf8mb4";
        assertThat(BackupService.extractTriggerCreateStatement(row))
            .isEqualTo("CREATE TRIGGER trg_device_active_group_ins BEFORE INSERT ON device FOR EACH ROW BEGIN END");
        assertThat(BackupService.extractTriggerCreateStatement("")).isNull();
    }

    @Test
    void buildsDropRoutinesSqlForInPlaceLiveRestore() {
        String rows = "PROCEDURE\trequire_active_business_group\n"
            + "PROCEDURE\trequire_active_visible_groups\n"
            + "FUNCTION\thelper_fn\n"
            + "PROCEDURE\tinvalid;name\n";
        assertThat(BackupService.buildDropRoutinesSql(rows))
            .isEqualTo(
                "DROP PROCEDURE IF EXISTS `require_active_business_group`;\n"
                + "DROP PROCEDURE IF EXISTS `require_active_visible_groups`;\n"
                + "DROP FUNCTION IF EXISTS `helper_fn`;\n"
            );
        assertThat(BackupService.buildDropRoutinesSql("")).isEmpty();
    }

    @Test
    void rejectsUnsupportedJdbcUrl() {
        BackupService service = new BackupService(null, null, null, null);
        ReflectionTestUtils.setField(service, "jdbcUrl", "jdbc:h2:mem:test");
        assertThatThrownBy(service::dbHost).isInstanceOf(IllegalArgumentException.class);
    }
}
