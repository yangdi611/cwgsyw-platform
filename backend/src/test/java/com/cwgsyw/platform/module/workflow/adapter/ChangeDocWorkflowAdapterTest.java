package com.cwgsyw.platform.module.workflow.adapter;

import com.cwgsyw.platform.module.changedoc.ChangeDocService;
import com.cwgsyw.platform.module.changedoc.entity.ChangeDoc;
import com.cwgsyw.platform.module.user.UserMapper;
import com.cwgsyw.platform.security.SecurityUser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ChangeDocWorkflowAdapterTest {
    @Mock ChangeDocService changeDocService;
    @Mock UserMapper userMapper;
    @InjectMocks ChangeDocWorkflowAdapter adapter;

    @Test
    void summaryDoesNotExposeBusinessToViewerWithoutReadPermission() {
        var summary = adapter.buildSummary("default", "41",
            user(Set.of("workflow:read", "change_doc:approve")));

        assertThat(summary.isAvailable()).isFalse();
        assertThat(summary.getBusinessTitle()).isNull();
        assertThat(summary.getBusinessUrl()).isNull();
        verify(changeDocService, never()).getForWorkflow("default", 41L);
    }

    @Test
    void readableSummaryContainsExactChangeDocumentUrl() {
        ChangeDoc doc = new ChangeDoc();
        doc.setId(41L);
        doc.setTenantId("default");
        doc.setChangeNo("CHG-41");
        doc.setTitle("Change 41");
        when(changeDocService.getForWorkflow("default", 41L)).thenReturn(doc);

        var summary = adapter.buildSummary("default", "41",
            user(Set.of("workflow:read", "change_doc:read")));

        assertThat(summary.isAvailable()).isTrue();
        assertThat(summary.getBusinessTitle()).isEqualTo("CHG-41");
        assertThat(summary.getBusinessUrl()).isEqualTo("/change-docs/41");
    }

    @Test
    void candidateNeedsNoGlobalApprovePermissionButDocMustBePendingInTheUsersTenant() {
        ChangeDoc pending = new ChangeDoc();
        pending.setStatus("pending");
        when(changeDocService.getForWorkflow("default", 41L)).thenReturn(pending);

        // 是否是候选人由流程运行时校验；适配器不再要求全局 change_doc:approve（YAN-132）
        assertThat(adapter.canApprove("default", "41", user(Set.of("change_doc:read")))).isTrue();
        // 单据不属于用户所在租户
        assertThat(adapter.canApprove("other-tenant", "41", user(Set.of("change_doc:approve")))).isFalse();
        assertThat(adapter.canApprove("default", "41", null)).isFalse();

        pending.setStatus("approved");
        assertThat(adapter.canApprove("default", "41", user(Set.of("change_doc:approve")))).isFalse();
    }

    @Test
    void configuredExtraPermissionIsStillEnforced() {
        org.springframework.test.util.ReflectionTestUtils.setField(adapter, "extraApprovePermission", "change_doc:approve");
        ChangeDoc pending = new ChangeDoc();
        pending.setStatus("pending");
        when(changeDocService.getForWorkflow("default", 41L)).thenReturn(pending);

        assertThat(adapter.canApprove("default", "41", user(Set.of("change_doc:read")))).isFalse();
        assertThat(adapter.canApprove("default", "41", user(Set.of("change_doc:approve")))).isTrue();
    }

    @Test
    void summaryIsHiddenFromViewerOfAnotherTenant() {
        var summary = adapter.buildSummary("other-tenant", "41", user(Set.of("change_doc:read")));
        assertThat(summary.isAvailable()).isFalse();
        verify(changeDocService, never()).getForWorkflow("other-tenant", 41L);
    }

    private SecurityUser user(Set<String> permissions) {
        return new SecurityUser(7L, "viewer", "", "default", 1L, "group", permissions);
    }
}
