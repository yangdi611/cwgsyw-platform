package com.cwgsyw.platform.module.ipam;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.cwgsyw.platform.common.lock.AdvisoryLockService;
import com.cwgsyw.platform.module.ipam.entity.IpPool;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface IpPoolMapper extends BaseMapper<IpPool> {

    @Insert("INSERT IGNORE INTO app_advisory_lock (lock_key) VALUES (#{lockKey})")
    int ensureCidrLockRow(@Param("lockKey") String lockKey);

    @Select("SELECT 1 FROM app_advisory_lock WHERE lock_key = #{lockKey} FOR UPDATE")
    Integer selectCidrLockRow(@Param("lockKey") String lockKey);

    default void lockTenantForCidrChange(String tenantId) {
        String key = AdvisoryLockService.normalizeKey("ip-pool:" + tenantId);
        ensureCidrLockRow(key);
        selectCidrLockRow(key);
    }

    @Select("SELECT COUNT(*) FROM ip_allocation WHERE pool_id = #{poolId} AND is_deleted = FALSE AND status = 'allocated'")
    int countAllocated(@Param("poolId") Long poolId);
}
