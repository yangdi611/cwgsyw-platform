package com.cwgsyw.platform.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OceanBaseFlywayConfigTest {

    @Test
    void detectsMysqlAndOceanBaseJdbcUrlsOnly() {
        assertThat(OceanBaseFlywayConfig.isMysqlCompatibleUrl("jdbc:mysql://oceanbase:2881/cwgsyw_platform")).isTrue();
        assertThat(OceanBaseFlywayConfig.isMysqlCompatibleUrl("jdbc:oceanbase://127.0.0.1:2881/cwgsyw")).isTrue();
        assertThat(OceanBaseFlywayConfig.isMysqlCompatibleUrl("jdbc:postgresql://postgres:5432/cwgsyw")).isFalse();
        assertThat(OceanBaseFlywayConfig.isMysqlCompatibleUrl("jdbc:h2:mem:test")).isFalse();
        assertThat(OceanBaseFlywayConfig.isMysqlCompatibleUrl(null)).isFalse();
    }

    @Test
    void buildsSafeCreateTableIfNotExistsDdl() {
        String sql = OceanBaseFlywayConfig.buildCreateSchemaHistoryTableSql("flyway_schema_history");
        assertThat(sql).contains("CREATE TABLE IF NOT EXISTS `flyway_schema_history`");
        assertThat(sql).contains("PRIMARY KEY (`installed_rank`)");
        assertThat(sql).contains("KEY `flyway_schema_history_s_idx` (`success`)");

        assertThatThrownBy(() -> OceanBaseFlywayConfig.buildCreateSchemaHistoryTableSql("bad;drop table x"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OceanBaseFlywayConfig.buildCreateSchemaHistoryTableSql(""))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
