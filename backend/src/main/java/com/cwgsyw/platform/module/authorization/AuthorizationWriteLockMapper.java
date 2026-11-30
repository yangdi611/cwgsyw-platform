package com.cwgsyw.platform.module.authorization;

import com.cwgsyw.platform.common.lock.AdvisoryLockService;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AuthorizationWriteLockMapper {

    @Insert("INSERT IGNORE INTO app_advisory_lock (lock_key) VALUES (#{lockKey})")
    int ensureAuthLockRow(@Param("lockKey") String lockKey);

    @Select("SELECT lock_key FROM app_advisory_lock WHERE lock_key = #{lockKey} FOR UPDATE")
    String selectAuthLockRow(@Param("lockKey") String lockKey);

    default Object lock(long lockKey) {
        String key = AdvisoryLockService.normalizeKey("auth-write:" + lockKey);
        ensureAuthLockRow(key);
        return selectAuthLockRow(key);
    }
}
