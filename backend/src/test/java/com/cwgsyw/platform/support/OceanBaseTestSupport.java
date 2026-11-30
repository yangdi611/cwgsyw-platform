package com.cwgsyw.platform.support;

import com.cwgsyw.platform.config.OceanBaseFlywayConfig;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

import javax.sql.DataSource;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.UUID;

/**
 * Shared OceanBase CE (MySQL mode) integration test harness.
 * Creates an isolated database per test class inside a running OB CE container
 * (default 127.0.0.1:12881, configurable via OB_TEST_HOST/OB_TEST_PORT/OB_TEST_USER/OB_TEST_PASSWORD)
 * and runs db/migration-ob (V1 + V2 + V3).
 */
public final class OceanBaseTestSupport {

    private static volatile Boolean cachedAvailable;

    private OceanBaseTestSupport() {
    }

    public static boolean isAvailable() {
        Boolean cached = cachedAvailable;
        if (cached != null) {
            return cached;
        }
        boolean ok = false;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host(), Integer.parseInt(port())), 1000);
            try (Connection conn = DriverManager.getConnection(adminJdbcUrl(), user(), password())) {
                ok = conn.isValid(2);
            }
        } catch (Exception ignored) {
            ok = false;
        }
        cachedAvailable = ok;
        return ok;
    }

    public static String host() {
        return envOrDefault("OB_TEST_HOST", "127.0.0.1");
    }

    public static String port() {
        return envOrDefault("OB_TEST_PORT", "12881");
    }

    public static String user() {
        return envOrDefault("OB_TEST_USER", "root@cwgsyw");
    }

    public static String password() {
        return envOrDefault("OB_TEST_PASSWORD", "");
    }

    public static String jdbcUrl(String dbName) {
        return "jdbc:mysql://" + host() + ":" + port() + "/" + dbName
            + "?useSSL=false&allowPublicKeyRetrieval=true&useUnicode=true"
            + "&characterEncoding=utf-8&serverTimezone=UTC&nullCatalogMeansCurrent=true";
    }

    public static String adminJdbcUrl() {
        return "jdbc:mysql://" + host() + ":" + port() + "/information_schema"
            + "?useSSL=false&allowPublicKeyRetrieval=true&useUnicode=true"
            + "&characterEncoding=utf-8&serverTimezone=UTC";
    }

    public static String createAndMigrateDatabase(String prefix) {
        String dbName = (prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8)).toLowerCase();
        try (Connection conn = DriverManager.getConnection(adminJdbcUrl(), user(), password());
             Statement st = conn.createStatement()) {
            st.execute("CREATE DATABASE `" + dbName + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "OceanBase CE test container unavailable at " + host() + ":" + port() + " (" + e.getMessage() + ")");
        }
        DataSource ds = dataSource(dbName);
        Flyway flyway = Flyway.configure()
            .dataSource(ds)
            .locations("classpath:db/migration-ob")
            .validateOnMigrate(false)
            .load();
        OceanBaseFlywayConfig.ensureSchemaHistoryTableIfMysqlCompatible(flyway);
        flyway.migrate();
        return dbName;
    }

    public static void dropDatabaseQuietly(String dbName) {
        if (dbName == null || dbName.isBlank()) return;
        try (Connection conn = DriverManager.getConnection(adminJdbcUrl(), user(), password());
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + dbName + "`");
        } catch (Exception ignored) {
        }
    }

    public static DataSource dataSource(String dbName) {
        DriverManagerDataSource ds = new DriverManagerDataSource(jdbcUrl(dbName), user(), password());
        ds.setDriverClassName("com.mysql.cj.jdbc.Driver");
        return ds;
    }

    public static long insertAndReturnId(JdbcTemplate jdbc, String sql, Object... args) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Expected generated key for SQL: " + sql);
        }
        return key.longValue();
    }

    private static String envOrDefault(String key, String fallback) {
        String v = System.getenv(key);
        return (v != null && !v.isBlank()) ? v : fallback;
    }
}
