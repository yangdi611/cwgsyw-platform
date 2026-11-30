package com.cwgsyw.platform.common.lock;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AdvisoryLockMapper {

    @Insert("INSERT IGNORE INTO app_advisory_lock (lock_key) VALUES (#{lockKey})")
    int ensureLockRow(@Param("lockKey") String lockKey);

    @Select("SELECT lock_key FROM app_advisory_lock WHERE lock_key = #{lockKey} FOR UPDATE")
    String lockRowForUpdate(@Param("lockKey") String lockKey);
}
