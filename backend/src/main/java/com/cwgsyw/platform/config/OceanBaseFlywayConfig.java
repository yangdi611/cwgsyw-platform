package com.cwgsyw.platform.config;

import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;

/**
 * Ensures Flyway 10 works cleanly on both full OceanBase CE and lightweight single-node
 * OceanBase seekdb. seekdb omits {@code information_schema.EVENTS}, which causes Flyway's
 * {@code MySQLSchema.doEmpty()} probe to fail on a brand-new database when
 * {@code flyway_schema_history} does not yet exist. Pre-creating the standard Flyway history
 * table when absent lets Flyway skip the empty-schema probe and execute all migrations normally.
 */
@Configuration
@ConditionalOnClass(Flyway.class)
public class OceanBaseFlywayConfig {

    private static final Logger log = LoggerFactory.getLogger(OceanBaseFlywayConfig.class);

    @Bean
    public FlywayMigrationStrategy oceanBaseFlywayMigrationStrategy() {
        return flyway -> {
            ensureSchemaHistoryTableIfMysqlCompatible(flyway);
            flyway.migrate();
        };
    }

    public static void ensureSchemaHistoryTableIfMysqlCompatible(Flyway flyway) {
        if (flyway == null || flyway.getConfiguration() == null) {
            return;
        }
        DataSource dataSource = flyway.getConfiguration().getDataSource();
        if (dataSource == null) {
            return;
        }
        String table = flyway.getConfiguration().getTable();
        if (table == null || table.isBlank()) {
            table = "flyway_schema_history";
        }
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            String url = meta != null ? meta.getURL() : null;
            if (!isMysqlCompatibleUrl(url)) {
                return;
            }
            String ddl = buildCreateSchemaHistoryTableSql(table);
            try (Statement st = conn.createStatement()) {
                st.execute(ddl);
            }
        } catch (SQLException e) {
            log.warn("Pre-creating Flyway history table '{}' failed (continuing with Flyway default flow): {}",
                    table, e.getMessage());
        }
    }

    public static boolean isMysqlCompatibleUrl(String jdbcUrl) {
        if (jdbcUrl == null) {
            return false;
        }
        String lower = jdbcUrl.toLowerCase(Locale.ROOT);
        return lower.startsWith("jdbc:mysql:") || lower.startsWith("jdbc:oceanbase:");
    }

    public static String buildCreateSchemaHistoryTableSql(String tableName) {
        if (tableName == null || !tableName.matches("^[a-zA-Z0-9_]+$")) {
            throw new IllegalArgumentException("Invalid Flyway schema history table name: " + tableName);
        }
        return "CREATE TABLE IF NOT EXISTS `" + tableName + "` ("
                + "`installed_rank` INT NOT NULL, "
                + "`version` VARCHAR(50) NULL, "
                + "`description` VARCHAR(200) NOT NULL, "
                + "`type` VARCHAR(20) NOT NULL, "
                + "`script` VARCHAR(1000) NOT NULL, "
                + "`checksum` INT NULL, "
                + "`installed_by` VARCHAR(100) NOT NULL, "
                + "`installed_on` TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                + "`execution_time` INT NOT NULL, "
                + "`success` TINYINT(1) NOT NULL, "
                + "PRIMARY KEY (`installed_rank`), "
                + "KEY `" + tableName + "_s_idx` (`success`)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";
    }
}
