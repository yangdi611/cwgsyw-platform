package com.cwgsyw.platform.common.lock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;

@ExtendWith(MockitoExtension.class)
class AdvisoryLockServiceTest {

    @Mock
    private AdvisoryLockMapper advisoryLockMapper;

    @InjectMocks
    private AdvisoryLockService advisoryLockService;

    @Test
    void ensuresRowThenLocksForUpdateInOrder() {
        advisoryLockService.lock("ip-pool:default");

        InOrder order = inOrder(advisoryLockMapper);
        order.verify(advisoryLockMapper).ensureLockRow("ip-pool:default");
        order.verify(advisoryLockMapper).lockRowForUpdate("ip-pool:default");
    }

    @Test
    void hashesKeysLongerThanMaxKeyLengthDeterministically() {
        String longKey = "wiki-title:" + "a".repeat(250);
        String normalized1 = AdvisoryLockService.normalizeKey(longKey);
        String normalized2 = AdvisoryLockService.normalizeKey(longKey);

        assertThat(normalized1).startsWith("sha256:").hasSize(71);
        assertThat(normalized1).isEqualTo(normalized2);
    }

    @Test
    void rejectsBlankKeys() {
        assertThatThrownBy(() -> advisoryLockService.lock("   "))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
