package com.cwgsyw.platform.module.cmdb.spatial;

import com.cwgsyw.platform.module.cmdb.spatial.mapper.SpatialRuntimeMapper;
import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpatialRuntimeMapperSqlTest {

    @Test
    void runtimeRowsCoalescesNullUStartAndUEndBeforeLeastAndGreatest() throws NoSuchMethodException {
        Method method = SpatialRuntimeMapper.class.getMethod("runtimeRows", Long.class, String.class);
        Select select = method.getAnnotation(Select.class);
        String sql = String.join("\n", select.value());

        assertTrue(sql.contains("COALESCE(CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(member.attrs, '$.u_end')), '') AS SIGNED),"),
                "u_end must coalesce NULL to rack height so MySQL/OB LEAST matches PostgreSQL NULL-ignoring semantics");
        assertTrue(sql.contains("GREATEST(1, COALESCE(CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(member.attrs, '$.u_start')), '') AS SIGNED), 1))"),
                "u_start must coalesce NULL to 1 so MySQL/OB GREATEST matches PostgreSQL NULL-ignoring semantics");
        assertFalse(sql.contains("LEFT JOIN LATERAL"), "runtimeRows must not use PG-only LEFT JOIN LATERAL");
    }
}
