package io.github.illuseahashmap.workflow.assignment.infrastructure.flowable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.illuseahashmap.workflow.assignment.application.AssignmentRuleService;
import io.github.illuseahashmap.workflow.assignment.application.port.PersonnelResolver;
import io.github.illuseahashmap.workflow.assignment.domain.AssignmentTarget;
import io.github.illuseahashmap.workflow.assignment.domain.AssignmentTargetType;
import io.github.illuseahashmap.workflow.assignment.domain.AssignmentType;
import io.github.illuseahashmap.workflow.assignment.domain.EmptyUserStrategy;
import io.github.illuseahashmap.workflow.assignment.domain.NodeAssignmentRule;
import io.github.illuseahashmap.workflow.process.application.WorkflowOperationAuditService;
import io.github.illuseahashmap.workflow.process.domain.WorkflowOperationAudit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.flowable.engine.delegate.DelegateExecution;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ExtendWith(MockitoExtension.class)
class FlowableAssigneeResolverTest {

    @Mock
    private AssignmentRuleService assignmentRuleService;
    @Mock
    private ObjectProvider<PersonnelResolver> personnelResolverProvider;
    @Mock
    private DelegateExecution execution;

    private FlowableAssigneeResolver resolver;

    @BeforeEach
    void setUp() {
        resolver = new FlowableAssigneeResolver(assignmentRuleService, personnelResolverProvider);
        when(execution.getCurrentActivityId()).thenReturn("review");
    }

    @Test
    void recordsOnlyActualRuleSelectionsUsingTheEngineTenant() {
        var audit = mock(AssignmentDecisionAudit.class);
        resolver = new FlowableAssigneeResolver(assignmentRuleService, personnelResolverProvider, audit);
        var variables = Map.<String, Object>of("tenantId", "other", "private", "do not log");
        var rule = new NodeAssignmentRule(11L, "tenant", "sample:3:1", "sample", 3, "review", 50,
                AssignmentType.MIXED, EmptyUserStrategy.AUTO_COMPLETE, true, null, List.of(),
                List.of(new AssignmentTarget(1L, AssignmentTargetType.ASSIGNEE, "a", 1),
                        new AssignmentTarget(2L, AssignmentTargetType.CANDIDATE_USER, "b", 2),
                        new AssignmentTarget(3L, AssignmentTargetType.CANDIDATE_GROUP, "c", 3),
                        new AssignmentTarget(4L, AssignmentTargetType.COUNTERSIGN_USER, "d", 4)),
                null, null);
        when(execution.getTenantId()).thenReturn("tenant");
        when(execution.getProcessDefinitionId()).thenReturn("sample:3:1");
        when(execution.getVariables()).thenReturn(variables);
        when(assignmentRuleService.match("tenant", "sample:3:1", "review", variables)).thenReturn(rule);

        assertThat(resolver.getAssignee(execution)).isEqualTo("a");
        assertThat(resolver.getCandidates(execution)).isEqualTo("b");
        assertThat(resolver.getCandidateGroups(execution)).isEqualTo("c");
        assertThat(resolver.getAssigneeList(execution)).containsExactly("d");
        for (String target : List.of("ASSIGNEE", "CANDIDATE_USER", "CANDIDATE_GROUP", "COUNTERSIGN_USER")) {
            verify(audit).resolved(execution, rule, target, false);
        }
        verifyNoInteractions(personnelResolverProvider);
    }

    @Test
    void fallbackResolverDoesNotSwallowAnAuditFailureOrRequeryPersonnel() {
        var audit = mock(AssignmentDecisionAudit.class);
        resolver = new FlowableAssigneeResolver(assignmentRuleService, personnelResolverProvider, audit);
        var personnel = mock(PersonnelResolver.class);
        when(execution.getTenantId()).thenReturn("tenant");
        when(execution.getProcessDefinitionId()).thenReturn("sample:3:1");
        when(execution.getVariables()).thenReturn(Map.of());
        when(personnelResolverProvider.getIfAvailable()).thenReturn(personnel);
        when(personnel.resolve("sample", "review", null, Map.of())).thenReturn(List.of("person"));
        doThrow(new IllegalStateException("audit unavailable"))
                .when(audit).resolved(execution, null, "PERSONNEL", true);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> resolver.getAssignee(execution))
                .hasMessage("audit unavailable");
        verify(personnel).resolve("sample", "review", null, Map.of());
    }

    @Test
    void configuredFallbackAssigneeRecordsTheDecisionAndManualOverrideSkipsIt() {
        var audit = mock(AssignmentDecisionAudit.class);
        resolver = new FlowableAssigneeResolver(assignmentRuleService, personnelResolverProvider, audit);
        var rule = new NodeAssignmentRule(11L, "tenant", "sample:3:1", "sample", 3, "review", 50,
                AssignmentType.CANDIDATE_USERS, EmptyUserStrategy.TO_ASSIGNEE, true, null, List.of(),
                List.of(new AssignmentTarget(1L, AssignmentTargetType.CANDIDATE_USER, "someone", 1),
                        new AssignmentTarget(2L, AssignmentTargetType.FALLBACK_ASSIGNEE, "fallback", 2)),
                null, null);
        when(execution.getVariable("review_assignee")).thenReturn("assigned").thenReturn(null);
        assertThat(resolver.getAssignee(execution)).isEqualTo("assigned");
        verifyNoInteractions(audit, assignmentRuleService);
        when(execution.getTenantId()).thenReturn("tenant");
        when(execution.getProcessDefinitionId()).thenReturn("sample:3:1");
        when(execution.getVariables()).thenReturn(Map.of());
        when(assignmentRuleService.match("tenant", "sample:3:1", "review", Map.of())).thenReturn(rule);
        assertThat(resolver.getAssignee(execution)).isEqualTo("fallback");
        verify(audit).resolved(execution, rule, "TO_ASSIGNEE", true);
    }

    @Test
    void repeatedEvaluationIsDeduplicatedOnlyWithinTheSameExecutionAndTransaction() {
        var events = new ArrayList<WorkflowOperationAudit>();
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("SELECT tenant_code FROM workflow_tenant WHERE tenant_id = ?",
                String.class, "engine-id")).thenReturn("audit-code");
        var audit = new AssignmentDecisionAudit(jdbc,
                new WorkflowOperationAuditService(events::add, () -> null, () -> null));
        when(execution.getTenantId()).thenReturn("engine-id");
        when(execution.getProcessInstanceId()).thenReturn("instance");
        when(execution.getProcessDefinitionId()).thenReturn("sample:3:1");
        when(execution.getId()).thenReturn("e1", "e1", "e2", "e2");

        TransactionSynchronizationManager.initSynchronization();
        try {
            audit.resolved(execution, null, "PERSONNEL", true);
            audit.resolved(execution, null, "PERSONNEL", true);
            audit.resolved(execution, null, "PERSONNEL", true);
            assertThat(events).hasSize(2);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.initSynchronization();
        try {
            audit.resolved(execution, null, "PERSONNEL", true);
            assertThat(events).hasSize(3).allSatisfy(event -> {
                assertThat(event.tenantCode()).isEqualTo("audit-code");
                assertThat(event.reason()).isNull();
                assertThat(event.actorType()).isEqualTo("SYSTEM");
                assertThat(event.processDefinitionKey()).isEqualTo("sample");
            });
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void manualAssigneeTakesPriorityOverRule() {
        when(execution.getVariable("review_assignee")).thenReturn("alice");

        assertThat(resolver.getAssignee(execution)).isEqualTo("alice");
        verifyNoInteractions(assignmentRuleService, personnelResolverProvider);
    }

    @Test
    void manualCandidateUsersTakePriorityOverRule() {
        when(execution.getVariable("review_assigneeList"))
                .thenReturn(List.of("alice", "bob"));

        assertThat(resolver.getCandidates(execution)).isEqualTo("alice,bob");
        assertThat(resolver.getAssigneeList(execution)).containsExactly("alice", "bob");
        verifyNoInteractions(assignmentRuleService, personnelResolverProvider);
    }
}
