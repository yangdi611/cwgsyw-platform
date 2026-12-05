package com.cwgsyw.platform.module.workflow.participant;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ApprovalParticipantServiceTest {
    @Mock ApprovalParticipantMapper mapper;
    @InjectMocks ApprovalParticipantService service;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), ApprovalParticipant.class);
    }

    @Test
    void newParticipantsAreInsertedWithTheirRole() {
        when(mapper.selectList(any())).thenReturn(List.of());

        service.record("default", "change_doc", "90", List.of(8L, 9L, 8L), ApprovalParticipantService.ROLE_CANDIDATE);

        ArgumentCaptor<ApprovalParticipant> inserted = ArgumentCaptor.forClass(ApprovalParticipant.class);
        verify(mapper, times(2)).insert(inserted.capture());
        assertThat(inserted.getAllValues()).extracting(ApprovalParticipant::getUserId).containsExactly(8L, 9L);
        assertThat(inserted.getAllValues()).allSatisfy(row -> {
            assertThat(row.getTenantId()).isEqualTo("default");
            assertThat(row.getBusinessType()).isEqualTo("change_doc");
            assertThat(row.getBusinessId()).isEqualTo("90");
            assertThat(row.getRoles()).isEqualTo("[\"candidate\"]");
        });
    }

    @Test
    void existingParticipantGainsTheNewRoleOnlyOnce() {
        ApprovalParticipant candidate = row(1L, 8L, "[\"candidate\"]");
        ApprovalParticipant approver = row(2L, 9L, "[\"candidate\",\"approver\"]");
        when(mapper.selectList(any())).thenReturn(List.of(candidate, approver));

        service.record("default", "change_doc", "90", List.of(8L, 9L), ApprovalParticipantService.ROLE_APPROVER);

        ArgumentCaptor<ApprovalParticipant> updated = ArgumentCaptor.forClass(ApprovalParticipant.class);
        verify(mapper).updateById(updated.capture());
        assertThat(updated.getValue().getId()).isEqualTo(1L);
        assertThat(updated.getValue().getRoles()).isEqualTo("[\"candidate\",\"approver\"]");
        verify(mapper, never()).insert(any(ApprovalParticipant.class));
    }

    @Test
    void incompleteInputIsIgnored() {
        service.record("", "change_doc", "90", List.of(8L), "candidate");
        service.record("default", "change_doc", null, List.of(8L), "candidate");
        service.record("default", "change_doc", "90", List.of(), "candidate");
        service.record("default", "change_doc", "90", (Long) null, "candidate");
        verifyNoInteractions(mapper);
    }

    @Test
    void rolesJsonIsReadDefensively() {
        assertThat(ApprovalParticipantService.readRoles(null)).isEmpty();
        assertThat(ApprovalParticipantService.readRoles("not json")).isEmpty();
        assertThat(ApprovalParticipantService.readRoles("[\"approver\"]")).containsExactly("approver");
    }

    @Test
    void participationQueriesAreScopedByTenantAndUser() {
        assertThat(service.isParticipant("default", "change_doc", "90", null)).isFalse();
        assertThat(service.businessIds("", "change_doc", 8L)).isEmpty();
        when(mapper.selectCount(any())).thenReturn(1L);
        assertThat(service.isParticipant("default", "change_doc", "90", 8L)).isTrue();
    }

    private static ApprovalParticipant row(Long id, Long userId, String roles) {
        ApprovalParticipant row = new ApprovalParticipant();
        row.setId(id);
        row.setUserId(userId);
        row.setRoles(roles);
        return row;
    }
}
