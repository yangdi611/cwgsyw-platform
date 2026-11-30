package com.cwgsyw.platform.module.backup;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.cwgsyw.platform.common.AuditLogMapper;
import com.cwgsyw.platform.common.PageResult;
import com.cwgsyw.platform.common.entity.AuditLog;
import com.cwgsyw.platform.module.backup.dto.BackupRecordVO;
import com.cwgsyw.platform.module.backup.entity.BackupRecord;
import com.cwgsyw.platform.module.user.UserMapper;
import com.cwgsyw.platform.module.user.entity.User;
import io.minio.*;
import io.minio.messages.DeleteRequest;
import io.minio.messages.Item;
import io.minio.messages.ListAllMyBucketsResult.Bucket;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 数据库 + MinIO 备份/恢复（OceanBase CE MySQL 模式）。
 * 备份产物为 tar.gz：根含 dump.sql（mysqldump 全库表/数据/存储过程）+ triggers.sql（SHOW CREATE TRIGGER 导出）+ minio/&lt;bucket&gt;/&lt;objectKey&gt;。
 * mysqldump/mysql/tar 由后端镜像（Dockerfile 中 Oracle MySQL 8 mysql-client + tar）提供。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BackupService {

    private static final String TAR_COMMAND = "/bin/tar";
    private static final String MYSQLDUMP_COMMAND = "/usr/bin/mysqldump";
    private static final String MYSQL_COMMAND = "/usr/bin/mysql";

    private final BackupMapper backupMapper;
    private final AuditLogMapper auditLogMapper;
    private final UserMapper userMapper;
    private final MinioClient minioClient;

    @Value("${spring.datasource.url}")
    private String jdbcUrl;
    @Value("${spring.datasource.username}")
    private String dbUser;
    @Value("${spring.datasource.password}")
    private String dbPassword;
    @Value("${backup.dir:/backups}")
    private String backupDir;
    @Value("${backup.retention-days:30}")
    private int retentionDays;

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss");

    // ===== query =====

    public PageResult<BackupRecordVO> list(int page, int size, String tenantId) {
        LambdaQueryWrapper<BackupRecord> q = new LambdaQueryWrapper<BackupRecord>()
                .eq(BackupRecord::getTenantId, tenantId)
                .eq(BackupRecord::getIsDeleted, false)
                .orderByDesc(BackupRecord::getCreatedAt);
        Page<BackupRecord> p = backupMapper.selectPage(new Page<>(page, size), q);
        return PageResult.of(p.convert(this::toVO));
    }

    public BackupRecord findOrThrow(Long id, String tenantId) {
        BackupRecord r = backupMapper.selectById(id);
        if (r == null || Boolean.TRUE.equals(r.getIsDeleted()) || !r.getTenantId().equals(tenantId)) {
            throw new IllegalArgumentException("备份记录不存在");
        }
        return r;
    }

    private BackupRecordVO toVO(BackupRecord r) {
        BackupRecordVO vo = new BackupRecordVO();
        vo.setId(r.getId());
        vo.setFileName(r.getFileName());
        vo.setFileSizeBytes(r.getFileSizeBytes());
        vo.setStatus(r.getStatus());
        vo.setBackupType(r.getBackupType());
        vo.setErrorMessage(r.getErrorMessage());
        vo.setCreatedBy(r.getCreatedBy());
        vo.setCreatedAt(r.getCreatedAt());
        if (r.getCreatedBy() != null) {
            User u = userMapper.selectById(r.getCreatedBy());
            vo.setCreatedByName(u != null ? u.getUsername() : null);
        }
        return vo;
    }

    // ===== JDBC URL parsing: jdbc:mysql://host:port/dbname?params or jdbc:oceanbase://host:port/dbname =====

    String dbHost() {
        return stripPrefix().split("/", 2)[0].split(":")[0];
    }

    String dbPort() {
        String[] hp = stripPrefix().split("/", 2)[0].split(":");
        return hp.length > 1 ? hp[1] : "2881";
    }

    String dbName() {
        String[] parts = stripPrefix().split("/", 2);
        return parts.length > 1 ? parts[1].split("[?]")[0] : "";
    }

    private String stripPrefix() {
        if (jdbcUrl == null) {
            throw new IllegalStateException("spring.datasource.url 未配置");
        }
        for (String prefix : List.of("jdbc:mysql://", "jdbc:oceanbase://", "jdbc:mariadb://", "jdbc:postgresql://")) {
            if (jdbcUrl.startsWith(prefix)) {
                return jdbcUrl.substring(prefix.length());
            }
        }
        throw new IllegalArgumentException("不支持的数据源 URL: " + jdbcUrl);
    }

    // ===== upload & import =====

    public BackupRecordVO importUpload(org.springframework.web.multipart.MultipartFile file,
                                       Long operatorId, String operatorIp, String tenantId) {
        String originalName = validateBackupUploadName(file.getOriginalFilename());
        Path backupRoot = Paths.get(backupDir).normalize().toAbsolutePath();
        Path dest = backupRoot.resolve(UUID.randomUUID() + ".tar.gz").normalize();
        if (!dest.startsWith(backupRoot)) {
            throw new IllegalArgumentException("备份文件路径不合法");
        }
        try {
            Files.createDirectories(backupRoot);
            Files.copy(file.getInputStream(), dest);

            BackupRecord record = new BackupRecord();
            record.setTenantId(tenantId);
            record.setFileName(originalName);
            record.setFilePath(dest.toString());
            record.setFileSizeBytes(Files.size(dest));
            record.setStatus("success");
            record.setBackupType("manual");
            record.setCreatedBy(operatorId);
            backupMapper.insert(record);

            writeAudit(tenantId, "upload", record.getId(), operatorId, operatorIp,
                    "上传备份文件 " + record.getFileName());
            return toVO(record);
        } catch (IOException e) {
            throw new RuntimeException("上传失败: " + e.getMessage(), e);
        }
    }

    private String validateBackupUploadName(String originalName) {
        if (originalName == null || originalName.isBlank() || !originalName.endsWith(".tar.gz")) {
            throw new IllegalArgumentException("仅支持 .tar.gz 格式的备份文件");
        }
        if (originalName.length() > 255
                || originalName.contains("/")
                || originalName.contains("\\")
                || originalName.contains("..")
                || originalName.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("备份文件名不合法");
        }
        return originalName;
    }

    // ===== create backup =====

    public BackupRecord createBackup(Long operatorId, String operatorIp, String tenantId) {
        String ts = LocalDateTime.now().format(TS);

        BackupRecord record = new BackupRecord();
        record.setTenantId(tenantId);
        record.setFileName("backup_" + ts + ".tar.gz");
        record.setStatus("running");
        record.setBackupType("manual");
        record.setCreatedBy(operatorId);
        backupMapper.insert(record);

        Path work = null;
        try {
            Files.createDirectories(Paths.get(backupDir));
            work = Files.createTempDirectory(Paths.get(backupDir), "tmp-");

            // 1) mysqldump (tables + data + routines) → dump.sql, SHOW CREATE TRIGGER → triggers.sql
            dumpDatabase(work.resolve("dump.sql"));
            dumpTriggers(work.resolve("triggers.sql"));
            // 2) MinIO objects → minio/<bucket>/<key>
            dumpMinio(work.resolve("minio"));
            // 3) tar -czf <backupDir>/<fileName> -C work .
            Path archive = Paths.get(backupDir, record.getFileName());
            runProcess(new ProcessBuilder(TAR_COMMAND, "-czf", archive.toString(), "-C", work.toString(), "."), null);

            long size = Files.size(archive);
            BackupRecord ok = new BackupRecord();
            ok.setId(record.getId());
            ok.setFilePath(archive.toString());
            ok.setFileSizeBytes(size);
            ok.setStatus("success");
            backupMapper.updateById(ok);
            record.setFilePath(archive.toString());
            record.setFileSizeBytes(size);
            record.setStatus("success");

            writeAudit(tenantId, "create", record.getId(), operatorId, operatorIp,
                    "创建备份 " + record.getFileName() + " (" + size + " bytes)");
            autoRotate(tenantId);
        } catch (Exception e) {
            log.error("备份失败 id={}", record.getId(), e);
            BackupRecord fail = new BackupRecord();
            fail.setId(record.getId());
            fail.setStatus("failed");
            fail.setErrorMessage(truncate(e.getMessage(), 1000));
            backupMapper.updateById(fail);
            record.setStatus("failed");
            record.setErrorMessage(e.getMessage());
            writeAudit(tenantId, "create", record.getId(), operatorId, operatorIp,
                    "备份失败: " + truncate(e.getMessage(), 200));
        } finally {
            deleteQuietly(work);
        }
        return record;
    }

    private void dumpDatabase(Path target) throws IOException, InterruptedException {
        String db = dbName();
        List<String> cmd = buildMysqlDumpCommand(dbHost(), dbPort(), dbUser, db, target.toString());
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (dbPassword != null && !dbPassword.isEmpty()) {
            pb.environment().put("MYSQL_PWD", dbPassword);
        }
        runProcess(pb, "mysqldump");
    }

    static List<String> buildMysqlDumpCommand(String host, String port, String user, String db, String resultFile) {
        return List.of(
                MYSQLDUMP_COMMAND,
                "-h", host, "-P", port, "-u", user,
                "--single-transaction",
                "--skip-lock-tables",
                "--skip-triggers",
                "--routines",
                "--set-gtid-purged=OFF",
                "--column-statistics=0",
                "--hex-blob",
                "--default-character-set=utf8mb4",
                // backup_record 是备份目录自身，不参与备份/恢复，否则恢复会回滚目录
                "--ignore-table=" + db + ".backup_record",
                "--result-file=" + resultFile,
                db
        );
    }

    private void dumpTriggers(Path target) throws IOException, InterruptedException {
        String db = dbName();
        String namesOut = runMysqlQuery(
                "SELECT TRIGGER_NAME FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = DATABASE() ORDER BY TRIGGER_NAME");
        StringBuilder sb = new StringBuilder();
        sb.append("DELIMITER //\n");
        for (String line : namesOut.split("\\R")) {
            String name = line.trim();
            if (name.isEmpty() || !name.matches("^[a-zA-Z0-9_]+$")) {
                continue;
            }
            String showOut = runMysqlQuery("SHOW CREATE TRIGGER `" + name + "`");
            String createStmt = extractTriggerCreateStatement(showOut);
            if (createStmt != null && !createStmt.isBlank()) {
                sb.append("DROP TRIGGER IF EXISTS `").append(name).append("` //\n");
                sb.append(createStmt.trim()).append(" //\n");
            }
        }
        sb.append("DELIMITER ;\n");
        Files.writeString(target, sb.toString());
    }

    static String extractTriggerCreateStatement(String tabSeparatedRow) {
        if (tabSeparatedRow == null || tabSeparatedRow.isBlank()) {
            return null;
        }
        // mysql -N -s -r returns: Trigger\tsql_mode\tSQL Original Statement\tcharset...
        String[] parts = tabSeparatedRow.split("\t");
        if (parts.length >= 3) {
            return parts[2];
        }
        return null;
    }

    private String runMysqlQuery(String sql) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(
                MYSQL_COMMAND, "-h", dbHost(), "-P", dbPort(), "-u", dbUser,
                "--default-character-set=utf8mb4", "-N", "-s", "-r", "-D", dbName(), "-e", sql);
        if (dbPassword != null && !dbPassword.isEmpty()) {
            pb.environment().put("MYSQL_PWD", dbPassword);
        }
        pb.redirectErrorStream(false);
        Process p = pb.start();
        String out;
        String err;
        try (InputStream is = p.getInputStream(); InputStream es = p.getErrorStream()) {
            out = new String(is.readAllBytes());
            err = new String(es.readAllBytes());
        }
        int code = p.waitFor();
        if (code != 0) {
            throw new IOException("mysql 查询退出码 " + code + ": " + truncate(err, 500));
        }
        return out;
    }

    private void dropExistingRoutines() throws IOException, InterruptedException {
        String routinesOut = runMysqlQuery(
                "SELECT ROUTINE_TYPE, ROUTINE_NAME FROM information_schema.ROUTINES " +
                "WHERE ROUTINE_SCHEMA = DATABASE() ORDER BY ROUTINE_TYPE, ROUTINE_NAME");
        String dropSql = buildDropRoutinesSql(routinesOut);
        if (!dropSql.isBlank()) {
            runMysqlQuery(dropSql);
        }
    }

    static String buildDropRoutinesSql(String routinesTabOutput) {
        if (routinesTabOutput == null || routinesTabOutput.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String line : routinesTabOutput.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\t");
            if (parts.length < 2) {
                continue;
            }
            String type = parts[0].trim().toUpperCase();
            String name = parts[1].trim();
            if ((!"PROCEDURE".equals(type) && !"FUNCTION".equals(type))
                    || !name.matches("^[a-zA-Z0-9_]+$")) {
                continue;
            }
            sb.append("DROP ").append(type).append(" IF EXISTS `").append(name).append("`;\n");
        }
        return sb.toString();
    }

    private void replaySqlFile(Path sqlFile, String label) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(
                MYSQL_COMMAND, "-h", dbHost(), "-P", dbPort(), "-u", dbUser,
                "--default-character-set=utf8mb4", dbName());
        if (dbPassword != null && !dbPassword.isEmpty()) {
            pb.environment().put("MYSQL_PWD", dbPassword);
        }
        pb.redirectInput(sqlFile.toFile());
        runProcess(pb, label);
    }

    private void dumpMinio(Path minioRoot) throws Exception {
        Files.createDirectories(minioRoot);
        for (Bucket bucket : minioClient.listBuckets()) {
            String name = bucket.name();
            Iterable<Result<Item>> objects = minioClient.listObjects(
                    ListObjectsArgs.builder().bucket(name).recursive(true).build());
            for (Result<Item> res : objects) {
                Item item = res.get();
                if (item.isDir()) continue;
                Path dest = minioRoot.resolve(name).resolve(item.objectName());
                Files.createDirectories(dest.getParent());
                try (InputStream in = minioClient.getObject(
                        GetObjectArgs.builder().bucket(name).object(item.objectName()).build())) {
                    Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    // ===== restore =====

    public void restoreBackup(Long id, Long operatorId, String operatorIp, String tenantId) {
        BackupRecord record = findOrThrow(id, tenantId);
        if (!"success".equals(record.getStatus()) || record.getFilePath() == null) {
            throw new IllegalArgumentException("该备份不可用于恢复");
        }
        Path archive = Paths.get(record.getFilePath());
        if (!Files.exists(archive)) {
            throw new IllegalArgumentException("备份文件已丢失: " + record.getFilePath());
        }

        Path work = null;
        // 恢复前快照当前备份目录（含本次操作的备份），用于恢复后重建——
        // 因为旧 dump 可能含 backup_record 表，psql 回放会把目录覆盖回备份时状态
        List<BackupRecord> catalogSnapshot = backupMapper.selectList(
                new LambdaQueryWrapper<BackupRecord>()
                        .eq(BackupRecord::getTenantId, tenantId)
                        .eq(BackupRecord::getIsDeleted, false));
        try {
            work = Files.createTempDirectory(Paths.get(backupDir), "restore-");
            // 1) extract
            runProcess(new ProcessBuilder(TAR_COMMAND, "-xzf", archive.toString(), "-C", work.toString()), null);
            // 2) restore DB (drop existing routines so in-place live restore never fails on duplicate CREATE PROCEDURE,
            //    then replay tables + data + routines from dump.sql, then triggers from triggers.sql)
            Path dump = work.resolve("dump.sql");
            if (Files.exists(dump)) {
                dropExistingRoutines();
                replaySqlFile(dump, "mysql(dump.sql)");
            }
            Path triggers = work.resolve("triggers.sql");
            if (Files.exists(triggers)) {
                replaySqlFile(triggers, "mysql(triggers.sql)");
            }
            // 3) restore MinIO objects
            Path minioRoot = work.resolve("minio");
            if (Files.isDirectory(minioRoot)) {
                restoreMinio(minioRoot);
            }
            // 4) 重建备份目录：清空 psql 可能回滚出来的旧目录，重放快照（保留真实文件列表）
            backupMapper.truncate();
            for (BackupRecord r : catalogSnapshot) {
                r.setId(null); // 让数据库重新分配自增 ID
                backupMapper.insert(r);
            }
            writeAudit(tenantId, "restore", id, operatorId, operatorIp,
                    "从备份恢复 " + record.getFileName());
        } catch (Exception e) {
            log.error("恢复失败 id={}", id, e);
            writeAudit(tenantId, "restore", id, operatorId, operatorIp,
                    "恢复失败: " + truncate(e.getMessage(), 200));
            throw new RuntimeException("恢复失败: " + e.getMessage(), e);
        } finally {
            deleteQuietly(work);
        }
    }

    private void restoreMinio(Path minioRoot) throws Exception {
        try (Stream<Path> bucketDirs = Files.list(minioRoot)) {
            for (Path bucketDir : (Iterable<Path>) bucketDirs::iterator) {
                if (!Files.isDirectory(bucketDir)) continue;
                String bucket = bucketDir.getFileName().toString();
                ensureBucket(bucket);
                clearBucket(bucket);
                try (Stream<Path> files = Files.walk(bucketDir)) {
                    for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                        String key = bucketDir.relativize(file).toString().replace('\\', '/');
                        minioClient.uploadObject(UploadObjectArgs.builder()
                                .bucket(bucket).object(key).filename(file.toString()).build());
                    }
                }
            }
        }
    }

    private void ensureBucket(String bucket) throws Exception {
        boolean exists = minioClient.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
        if (!exists) {
            minioClient.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
        }
    }

    private void clearBucket(String bucket) throws Exception {
        List<DeleteRequest.Object> toDelete = new ArrayList<>();
        for (Result<Item> res : minioClient.listObjects(
                ListObjectsArgs.builder().bucket(bucket).recursive(true).build())) {
            toDelete.add(new DeleteRequest.Object(res.get().objectName()));
        }
        if (toDelete.isEmpty()) return;
        for (Result<?> r : minioClient.removeObjects(
                RemoveObjectsArgs.builder().bucket(bucket).objects(toDelete).build())) {
            r.get(); // 触发执行，忽略单对象错误外的异常
        }
    }

    // ===== delete & rotation =====

    public void delete(Long id, Long operatorId, String operatorIp, String tenantId) {
        BackupRecord record = findOrThrow(id, tenantId);
        if (record.getFilePath() != null) {
            try {
                Files.deleteIfExists(Paths.get(record.getFilePath()));
            } catch (IOException e) {
                log.warn("删除备份文件失败 {}: {}", record.getFilePath(), e.getMessage());
            }
        }
        backupMapper.deleteById(id); // @TableLogic 软删
        writeAudit(tenantId, "delete", id, operatorId, operatorIp, "删除备份 " + record.getFileName());
    }

    /** 删除超过保留期的成功备份（物理删文件 + 逻辑删记录）。 */
    private void autoRotate(String tenantId) {
        LocalDateTime cutoff = LocalDateTime.now().minusDays(retentionDays);
        List<BackupRecord> old = backupMapper.selectList(new LambdaQueryWrapper<BackupRecord>()
                .eq(BackupRecord::getTenantId, tenantId)
                .eq(BackupRecord::getIsDeleted, false)
                .lt(BackupRecord::getCreatedAt, cutoff));
        for (BackupRecord r : old) {
            if (r.getFilePath() != null) {
                try {
                    Files.deleteIfExists(Paths.get(r.getFilePath()));
                } catch (IOException e) {
                    log.warn("轮转删除文件失败 {}: {}", r.getFilePath(), e.getMessage());
                }
            }
            backupMapper.deleteById(r.getId());
        }
    }

    // ===== helpers =====

    private void runProcess(ProcessBuilder pb, String label) throws IOException, InterruptedException {
        pb.redirectErrorStream(true);
        Process p = pb.start();
        StringBuilder out = new StringBuilder();
        try (InputStream is = p.getInputStream()) {
            byte[] buf = is.readAllBytes();
            out.append(new String(buf));
        }
        int code = p.waitFor();
        if (code != 0) {
            throw new IOException((label != null ? label : "process") + " 退出码 " + code + ": " + truncate(out.toString(), 500));
        }
    }

    private void deleteQuietly(Path dir) {
        if (dir == null) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException e) {
            log.warn("清理临时目录失败 {}: {}", dir, e.getMessage());
        }
    }

    private String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private void writeAudit(String tenantId, String action, Long targetId, Long operatorId,
                            String operatorIp, String remark) {
        auditLogMapper.insert(AuditLog.builder()
                .tenantId(tenantId)
                .module("backup")
                .action(action)
                .targetId(targetId)
                .targetType("backup")
                .operatorId(operatorId)
                .operatorIp(operatorIp)
                .remark(remark)
                .createdAt(LocalDateTime.now())
                .build());
    }
}
