package com.cwgsyw.platform.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class MyBatisPlusConfigTest {

    @Test
    void resolvesMysqlDialectForOceanBaseAndMysqlUrls() {
        assertThat(MyBatisPlusConfig.resolveDbType("jdbc:mysql://localhost:12881/cwgsyw_platform")).isEqualTo(DbType.MYSQL);
        assertThat(MyBatisPlusConfig.resolveDbType("jdbc:oceanbase://localhost:2881/cwgsyw_platform")).isEqualTo(DbType.MYSQL);
        assertThat(MyBatisPlusConfig.resolveDbType("jdbc:postgresql://localhost:5432/cwgsyw_platform")).isEqualTo(DbType.POSTGRE_SQL);
        assertThat(MyBatisPlusConfig.resolveDbType("")).isEqualTo(DbType.POSTGRE_SQL);
    }

    @Test
    void registersOptimisticLockAndPaginationInterceptors() {
        MyBatisPlusConfig config = new MyBatisPlusConfig();
        ReflectionTestUtils.setField(config, "datasourceUrl", "jdbc:mysql://127.0.0.1:2881/cwgsyw");
        MybatisPlusInterceptor interceptor = config.mybatisPlusInterceptor();

        assertThat(interceptor.getInterceptors()).hasSize(2);
        assertThat(interceptor.getInterceptors().get(0)).isInstanceOf(OptimisticLockerInnerInterceptor.class);
        assertThat(interceptor.getInterceptors().get(1)).isInstanceOf(PaginationInnerInterceptor.class);
        PaginationInnerInterceptor pagination = (PaginationInnerInterceptor) interceptor.getInterceptors().get(1);
        assertThat(pagination.getDbType()).isEqualTo(DbType.MYSQL);
    }
}
