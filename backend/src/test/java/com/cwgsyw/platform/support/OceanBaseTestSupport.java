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
 *
 * <p>Local run: {@code docker compose -f docker-compose.ob.yml up -d oceanbase}, wait until it is healthy,
 * then run {@code mvn test} in {@code backend/}. Without a reachable instance the dependent tests are skipped.
 *
 * <p>CI sets {@code OB_TEST_REQUIRED=true} and starts seekdb as a service container
 * ({@code .github/workflows/security-checks.yml}); an unreachable instance then fails the tests instead of
 * silently skipping them (YAN-146).
 */
public final class OceanBaseTestSupport {

    private static volatile Boolean cachedAvailable;
    private static volatile String lastUnavailableReason;

    private OceanBaseTestSupport() {
    }

    /**
     * Whether OceanBase is reachable. Used by {@code @EnabledIf}; when {@link #isRequired()} is true an
     * unreachable instance throws instead of returning {@code false}, so the test class errors rather than
     * being disabled.
     */
    public static boolean isAvailable() {
        Boolean cached = cachedAvailable;
        if (cached == null) {
            boolean ok = false;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host(), Integer.parseInt(port())), 1000);
                try (Connection conn = DriverManager.getConnection(adminJdbcUrl(), user(), password())) {
                    ok = conn.isValid(2);
                }
            } catch (Exception e) {
                ok = false;
                lastUnavailableReason = e.getMessage();
            }
            cachedAvailable = ok;
            cached = ok;
        }
        if (!cached && isRequired()) {
            throw new IllegalStateException(unavailableMessage(lastUnavailableReason));
        }
        return cached;
    }

    /** {@code OB_TEST_REQUIRED=true}: OceanBase must be reachable; tests fail instead of being skipped. */
    public static boolean isRequired() {
        return Boolean.parseBoolean(envOrDefault("OB_TEST_REQUIRED", "false"));
    }

    /**
     * Ends the current test because OceanBase is unreachable: fails when {@code required},
     * otherwise aborts it as skipped (the historical behaviour).
     */
    static void failOrSkipUnavailable(boolean required, String message, Exception cause) {
        if (required) {
            throw new IllegalStateException(message, cause);
        }
        Assumptions.assumeTrue(false, message);
    }

    private static String unavailableMessage(String reason) {
        return "OceanBase CE test container unavailable at " + host() + ":" + port() + " (" + reason + ")"
            + (isRequired() ? "; OB_TEST_REQUIRED=true" : "");
    }

    public static String host() {
        return envOrDefault("OB_TEST_HOST", "127.0.0.1");
    }

    public static String port() {
        return envOrDefault("OB_TEST_PORT", "12881");
    }

    public static String user() {
        return envOrDefault("OB_TEST_USER", "root");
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
            failOrSkipUnavailable(isRequired(), unavailableMessage(e.getMessage()), e);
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
