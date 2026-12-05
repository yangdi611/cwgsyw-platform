package com.cwgsyw.platform.module.workflow.adapter;

import com.cwgsyw.platform.common.AuditLogMapper;
import com.cwgsyw.platform.module.notification.NotificationService;
import com.cwgsyw.platform.module.user.UserMapper;
import com.cwgsyw.platform.module.wiki.WikiPageMapper;
import com.cwgsyw.platform.module.wiki.entity.WikiPage;
import com.cwgsyw.platform.security.SecurityUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/** YAN-132：Wiki 发布审批原来只校验 wiki:publish，不校验租户和页面状态。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WikiWorkflowAdapterTest {
    @Mock WikiPageMapper pageMapper;
    @Mock UserMapper userMapper;
    @Mock NotificationService notificationService;
    @Mock AuditLogMapper auditLogMapper;
    @InjectMocks WikiWorkflowAdapter adapter;

    private WikiPage page;

    @BeforeEach
    void pageInReview() {
        page = new WikiPage();
        page.setId(12L);
        page.setTenantId("default");
        page.setSpaceId(3L);
        page.setTitle("值班手册");
        page.setStatus("review");
        page.setIsDeleted(false);
        when(pageMapper.selectById(12L)).thenReturn(page);
    }

    @Test
    void candidateInTheSameTenantCanApproveAPageInReviewWithoutWikiPublish() {
        assertThat(adapter.canApprove("default", "12", user("default", Set.of()))).isTrue();
    }

    @Test
    void userOfAnotherTenantCannotApproveOrSeeTheSummary() {
        SecurityUser outsider = user("other-tenant", Set.of("wiki:publish"));
        assertThat(adapter.canApprove("default", "12", outsider)).isFalse();
        assertThat(adapter.buildSummary("default", "12", outsider).isAvailable()).isFalse();
        // 单据租户参数与页面租户不一致
        assertThat(adapter.canApprove("other-tenant", "12", outsider)).isFalse();
    }

    @Test
    void pageMustStillBeInReviewAndNotDeleted() {
        page.setStatus("published");
        assertThat(adapter.canApprove("default", "12", user("default", Set.of()))).isFalse();
        page.setStatus("review");
        page.setIsDeleted(true);
        assertThat(adapter.canApprove("default", "12", user("default", Set.of()))).isFalse();
        assertThat(adapter.canApprove("default", "not-a-number", user("default", Set.of()))).isFalse();
    }

    @Test
    void configuredExtraPermissionIsEnforced() {
        ReflectionTestUtils.setField(adapter, "extraApprovePermission", "wiki:publish");
        assertThat(adapter.canApprove("default", "12", user("default", Set.of()))).isFalse();
        assertThat(adapter.canApprove("default", "12", user("default", Set.of("wiki:publish")))).isTrue();
    }

    @Test
    void summaryForSameTenantViewerLinksToThePage() {
        var summary = adapter.buildSummary("default", "12", user("default", Set.of()));
        assertThat(summary.isAvailable()).isTrue();
        assertThat(summary.getBusinessUrl()).isEqualTo("/wiki/3/12");
    }

    private static SecurityUser user(String tenantId, Set<String> permissions) {
        return new SecurityUser(8L, "reviewer", "", tenantId, 3L, "group", permissions);
    }
}
