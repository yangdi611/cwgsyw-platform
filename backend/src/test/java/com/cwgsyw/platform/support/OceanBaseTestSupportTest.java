package com.cwgsyw.platform.support;

import org.junit.jupiter.api.Test;
import org.opentest4j.TestAbortedException;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * YAN-146: an unreachable OceanBase must fail the build when required (CI) and keep skipping otherwise (local).
 */
class OceanBaseTestSupportTest {

    @Test
    void unavailableOceanBaseFailsWhenRequired() {
        SQLException cause = new SQLException("Connection refused");

        assertThatThrownBy(() -> OceanBaseTestSupport.failOrSkipUnavailable(true, "OceanBase down", cause))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("OceanBase down")
            .hasCause(cause);
    }

    @Test
    void unavailableOceanBaseIsSkippedWhenNotRequired() {
        assertThatThrownBy(() -> OceanBaseTestSupport.failOrSkipUnavailable(false, "OceanBase down",
            new SQLException("Connection refused")))
            .isInstanceOf(TestAbortedException.class)
            .hasMessageContaining("OceanBase down");
    }
}
