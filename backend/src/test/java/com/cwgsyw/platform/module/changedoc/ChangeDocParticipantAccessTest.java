package com.cwgsyw.platform.module.changedoc;

import com.cwgsyw.platform.common.AuditLogMapper;
import com.cwgsyw.platform.common.BusinessException;
import com.cwgsyw.platform.module.ai.AiGatewayService;
import com.cwgsyw.platform.module.changedoc.dto.AiGenerateRequest;
import com.cwgsyw.platform.module.changedoc.dto.UpdateChangeDocRequest;
import com.cwgsyw.platform.module.changedoc.entity.ChangeDoc;
import com.cwgsyw.platform.module.cmdb.mapper.CiInstanceMapper;
import com.cwgsyw.platform.module.cmdb.mapper.CiModelMapper;
import com.cwgsyw.platform.module.notification.NotificationService;
import com.cwgsyw.platform.module.sharedfile.SharedFileService;
import com.cwgsyw.platform.module.user.UserMapper;
import com.cwgsyw.platform.module.workflow.identity.ApprovalIdentityService;
import com.cwgsyw.platform.module.workflow.participant.ApprovalParticipantService;
import com.cwgsyw.platform.security.SecurityUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * YAN-132 验收：流程参与人只能只读查看变更单。用真实的 {@link ChangeDocAccessPolicy}，
 * 参与人逐个调用每一个写入或流转方法，都按“不存在”拒绝，且不发生任何写入。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ChangeDocParticipantAccessTest {
    @Mock ChangeDocMapper changeDocMapper;
    @Mock ChangeDocSnapshotMapper changeDocSnapshotMapper;
    @Mock ChangeDocFieldMapper changeDocFieldMapper;
    @Mock ChangeDocTemplateMapper changeDocTemplateMapper;
    @Mock ChangeDocCiLinkMapper changeDocCiLinkMapper;
    @Mock CiInstanceMapper ciInstanceMapper;
    @Mock CiModelMapper ciModelMapper;
    @Mock AuditLogMapper auditLogMapper;
    @Mock AiGatewayService aiGatewayService;
    @Mock UserMapper userMapper;
    @Mock ObjectMapper objectMapper;
    @Mock ExportService exportService;
    @Mock SharedFileService sharedFileService;
    @Mock TableFieldSupport tableFieldSupport;
    @Mock ChangeDocLinkService changeDocLinkService;
    @Mock NotificationService notificationService;
    @Mock ChangeDocAccessPolicy unusedPolicyMock;
    @Mock ApprovalIdentityService identityService;
    @Mock ApprovalParticipantService participantService;

    @InjectMocks ChangeDocService service;

    private static final Long DOC_ID = 90L;
    /** 安全组成员：不是申请人、不是申请人所在组的组长，只是这张单据的流程参与人。 */
    private final SecurityUser participant = new SecurityUser(8L, "security-member", "", "default", 3L, "group",
        Set.of("change_doc:read", "change_doc:update", "change_doc:delete", "change_doc:approve"));

    @BeforeEach
    void realAccessPolicy() {
        ChangeDocAccessPolicy policy = new ChangeDocAccessPolicy(changeDocMapper, userMapper, auditLogMapper,
            identityService, participantService);
        ReflectionTestUtils.setField(service, "accessPolicy", policy);
        ChangeDoc doc = new ChangeDoc();
        doc.setId(DOC_ID);
        doc.setTenantId("default");
        doc.setApplicantId(1L);
        doc.setStatus("pending");
        when(changeDocMapper.selectById(DOC_ID)).thenReturn(doc);
        when(changeDocMapper.selectForUpdate("default", DOC_ID)).thenReturn(doc);
        when(participantService.isParticipant("default", "change_doc", "90", 8L)).thenReturn(true);
    }

    @TestFactory
    Stream<DynamicTest> participantIsRejectedByEveryWriteMethod() {
        Map<String, Executable> writes = new LinkedHashMap<>();
        writes.put("update", () -> service.update(participant, DOC_ID, new UpdateChangeDocRequest()));
        writes.put("submit", () -> service.submit(participant, DOC_ID));
        writes.put("submitPlan", () -> service.submitPlan(participant, DOC_ID));
        writes.put("approve", () -> service.approve(participant, DOC_ID, "越权", true));
        writes.put("lockPendingForWorkflowDecision", () -> service.lockPendingForWorkflowDecision(participant, DOC_ID));
        writes.put("generateAiContent", () -> service.generateAiContent(participant, DOC_ID, new AiGenerateRequest()));
        writes.put("delete", () -> service.delete(participant, DOC_ID));
        writes.put("addCiLinks", () -> service.addCiLinks(participant, DOC_ID, List.of()));
        writes.put("removeCiLink", () -> service.removeCiLink(participant, DOC_ID, 1L));
        writes.put("purgeRemediationTest", () -> service.purgeRemediationTest(participant, DOC_ID, "REM_marker"));
        writes.put("validateRemediationTest", () -> service.validateRemediationTest(participant, DOC_ID, "REM_marker"));
        return writes.entrySet().stream().map(entry -> DynamicTest.dynamicTest(entry.getKey(), () -> {
            BusinessException error = assertThrows(BusinessException.class, entry.getValue());
            assertThat(error.getErrorCode()).isEqualTo("RESOURCE_NOT_FOUND");
            verify(changeDocMapper, never()).updateById(any(ChangeDoc.class));
            verify(changeDocMapper, never()).deleteById(DOC_ID);
            verify(changeDocMapper, never()).selectForUpdate(any(), any());
            verify(changeDocCiLinkMapper, never()).insert(any(com.cwgsyw.platform.module.changedoc.entity.ChangeDocCiLink.class));
            verify(auditLogMapper, never()).insert(any(com.cwgsyw.platform.common.entity.AuditLog.class));
        }));
    }

    @Test
    void participantCanReadSubResourcesWithoutDuplicateViewAudits() {
        assertThat(service.listSnapshots(participant, DOC_ID)).isEmpty();
        assertThat(service.listCiLinks(participant, DOC_ID)).isEmpty();
        verify(auditLogMapper, never()).insert(any(com.cwgsyw.platform.common.entity.AuditLog.class));
    }
}
