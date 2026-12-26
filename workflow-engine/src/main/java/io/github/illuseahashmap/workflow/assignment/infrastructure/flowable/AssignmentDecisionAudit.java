package io.github.illuseahashmap.workflow.assignment.infrastructure.flowable;

import io.github.illuseahashmap.workflow.assignment.domain.NodeAssignmentRule;
import io.github.illuseahashmap.workflow.process.application.WorkflowOperationAuditService;
import org.flowable.engine.delegate.DelegateExecution;
import org.flowable.task.service.delegate.DelegateTask;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Only committed Flowable decisions are audit evidence. Never capture variables or handler values. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class AssignmentDecisionAudit {

    private final JdbcTemplate jdbc;
    private final WorkflowOperationAuditService audit;

    public AssignmentDecisionAudit(JdbcTemplate jdbc, WorkflowOperationAuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public void resolved(DelegateExecution execution, NodeAssignmentRule rule, String target, boolean fallback) {
        // Flowable may evaluate an expression several times while materializing one task.
        // Keep only identifiers and scope the marker to this transaction, including rollback.
        var marker = new Resolution(execution.getTenantId(), execution.getProcessInstanceId(),
                execution.getId(), execution.getCurrentActivityId(), rule == null ? null : rule.id(), target);
        boolean synchronizedTx = TransactionSynchronizationManager.isSynchronizationActive();
        if (synchronizedTx && TransactionSynchronizationManager.getSynchronizations().contains(marker)) {
            return;
        }
        record(marker.tenant(), marker.instance(), execution.getProcessDefinitionId(), marker.node(),
                null, rule, target, fallback);
        if (synchronizedTx) {
            TransactionSynchronizationManager.registerSynchronization(marker);
        }
    }

    public void fallback(DelegateTask task, NodeAssignmentRule rule) {
        record(task.getTenantId(), task.getProcessInstanceId(), task.getProcessDefinitionId(),
                task.getTaskDefinitionKey(), task.getId(), rule, rule.emptyUserStrategy().name(), true);
    }

    private void record(String tenant, String instance, String definition, String node,
                        String task, NodeAssignmentRule rule, String target, boolean fallback) {
        if (rule != null && (!rule.tenantId().equals(tenant) || !rule.processDefinitionId().equals(definition)
                || !rule.taskDefinitionKey().equals(node))) {
            throw new IllegalStateException("Assignment rule does not match the Flowable execution");
        }
        // Flowable stores the platform tenant ID. RLS and operation history use its tenant code.
        String code = jdbc.queryForObject(
                "SELECT tenant_code FROM workflow_tenant WHERE tenant_id = ?", String.class, tenant);
        String key = rule == null ? definition.split(":", 2)[0] : rule.processDefinitionKey();
        String reason = rule == null ? null : "{\"ruleId\":" + rule.id() + ",\"version\":" + rule.version()
                + ",\"priority\":" + rule.priority() + "}";
        audit.recordSystem(code, fallback ? "ASSIGNMENT_FALLBACK_SELECTED" : "ASSIGNMENT_RULE_MATCHED",
                instance, key, task, node, fallback ? "UNASSIGNED" : null, target, reason);
    }

    private record Resolution(String tenant, String instance, String execution, String node,
                              Long rule, String target) implements TransactionSynchronization {
    }
}
