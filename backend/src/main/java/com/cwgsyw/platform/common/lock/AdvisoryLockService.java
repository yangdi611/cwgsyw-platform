package com.cwgsyw.platform.common.lock;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Transaction-scoped advisory lock backed by app_advisory_lock row locking (SELECT ... FOR UPDATE).
 * Releases automatically on transaction commit or rollback, avoiding connection-pool session leaks.
 */
@Service
@RequiredArgsConstructor
public class AdvisoryLockService {

    static final int MAX_KEY_LENGTH = 191;

    private final AdvisoryLockMapper advisoryLockMapper;

    public void lock(String rawKey) {
        String key = normalizeKey(rawKey);
        advisoryLockMapper.ensureLockRow(key);
        advisoryLockMapper.lockRowForUpdate(key);
    }

    public static String normalizeKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new IllegalArgumentException("lockKey must not be blank");
        }
        if (rawKey.length() <= MAX_KEY_LENGTH) {
            return rawKey;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(rawKey.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
