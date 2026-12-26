package io.github.illuseahashmap.workflow.integration;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.illuseahashmap.workflow.WorkflowAgentServiceApplication;
import io.github.illuseahashmap.workflow.assignment.domain.AssignmentFallbackAction;
import io.github.illuseahashmap.workflow.assignment.domain.AssignmentFallbackCommandRepository;
import io.github.illuseahashmap.workflow.assignment.domain.AssignmentTarget;
import io.github.illuseahashmap.workflow.assignment.domain.AssignmentTargetType;
import io.github.illuseahashmap.workflow.assignment.domain.AssignmentType;
import io.github.illuseahashmap.workflow.assignment.domain.EmptyUserStrategy;
import io.github.illuseahashmap.workflow.assignment.domain.NodeAssignmentRule;
import io.github.illuseahashmap.workflow.assignment.domain.NodeAssignmentRuleRepository;
import io.github.illuseahashmap.workflow.shared.context.CurrentTraceContext;
import java.util.List;
import java.util.Map;
import org.flowable.engine.RepositoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(classes = WorkflowAgentServiceApplication.class)
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AssignmentDecisionAuditIntegrationTest {

    @Container
    private static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:17-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", DB::getJdbcUrl);
        r.add("spring.datasource.username", DB::getUsername);
        r.add("spring.datasource.password", DB::getPassword);
        r.add("spring.flyway.baseline-on-migrate", () -> "true");
        r.add("spring.flyway.baseline-version", () -> "0");
        r.add("flowable.database-schema-update", () -> "true");
        r.add("flowable.async-executor-activate", () -> "false");
        r.add("workflow.runtime.environment", () -> "test");
        r.add("workflow.security.enabled", () -> "false");
        r.add("workflow.auth.bootstrap-admin.enabled", () -> "false");
        r.add("workflow.auth.token.secret", () -> "assignment-test-token-secret-more-than-32-bytes");
        r.add("workflow.agent.worker.enabled", () -> "false");
    }

    @Autowired JdbcTemplate db;
    @Autowired RepositoryService repository;
    @Autowired RuntimeService runtime;
    @Autowired TaskService tasks;
    @Autowired NodeAssignmentRuleRepository rules;
    @Autowired AssignmentFallbackCommandRepository commands;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void commitsOnlyTheRealResolutionAndRollsBackQueuedDecisionsWithTheirTask() {
        db.update("INSERT INTO workflow_tenant(tenant_id,tenant_code,tenant_name) VALUES ('engine-id','audit-code','Audit')");
        var deployment = repository.createDeployment().tenantId("engine-id").addString("audit.bpmn20.xml", """
                <definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"
                    xmlns:flowable="http://flowable.org/bpmn" targetNamespace="assignment">
                  <process id="auditApproval" isExecutable="true">
                    <startEvent id="start"/>
                    <sequenceFlow id="enter" sourceRef="start" targetRef="review"/>
                    <userTask id="review" flowable:assignee="${assigneeService.getAssignee(execution)}">
                      <extensionElements>
                        <flowable:taskListener event="create" delegateExpression="${assignmentFallbackTaskListener}"/>
                      </extensionElements>
                    </userTask>
                    <sequenceFlow id="exit" sourceRef="review" targetRef="end"/>
                    <endEvent id="end"/>
                  </process>
                </definitions>
                """).deploy();
        var definition = repository.createProcessDefinitionQuery().deploymentId(deployment.getId()).singleResult();
        String id = definition.getId();
        var rule = rules.save(new NodeAssignmentRule(null, "engine-id", id, "auditApproval", definition.getVersion(),
                "review", 17, AssignmentType.ASSIGNEE, EmptyUserStrategy.AUTO_REJECT, true, "private-description",
                List.of(), List.of(new AssignmentTarget(null, AssignmentTargetType.ASSIGNEE, "private-handler", 1)),
                null, null));
        // Simulate a background continuation. The engine tenant wins even over conflicting variables.
        var input = Map.<String, Object>of("tenantId", "another-id", "tenantCode", "another-code",
                "comment", "private-comment");
        CurrentTraceContext.set("audit-integration-trace");
        try {
            var instance = runtime.startProcessInstanceById(id, input);
            var task = tasks.createTaskQuery().processInstanceId(instance.getId()).singleResult();
            assertThat(task.getAssignee()).isEqualTo("private-handler");
            var event = db.queryForMap("SELECT * FROM workflow_operation_audit WHERE process_instance_id=?", instance.getId());
            assertThat(event).containsEntry("event_type", "ASSIGNMENT_RULE_MATCHED")
                    .containsEntry("actor_type", "SYSTEM").containsEntry("tenant_code", "audit-code")
                    .containsEntry("subject", "review").containsEntry("next_state", "ASSIGNEE")
                    .containsEntry("process_definition_key", "auditApproval")
                    .containsEntry("trace_id", "audit-integration-trace")
                    .containsEntry("reason", "{\"ruleId\":" + rule.id() + ",\"version\":" + definition.getVersion()
                            + ",\"priority\":17}");
            assertThat(event.toString()).doesNotContain("private-", "another-");
        } finally {
            CurrentTraceContext.clear();
        }

        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            // No ASSIGNEE for this BPMN expression. The listener must select the rule's fallback.
            rules.update(new NodeAssignmentRule(rule.id(), "engine-id", id, "auditApproval", definition.getVersion(),
                    "review", 17, AssignmentType.CANDIDATE_USERS, EmptyUserStrategy.AUTO_REJECT, true, null, List.of(),
                    List.of(new AssignmentTarget(null, AssignmentTargetType.CANDIDATE_USER, "private-candidate", 1)),
                    null, null));
            var instance = runtime.startProcessInstanceById(id, input);
            var task = tasks.createTaskQuery().processInstanceId(instance.getId()).singleResult();
            assertThat(task.getAssignee()).isNull();
            assertThat(commands.enqueueIfAbsent("engine-id", task.getId(), instance.getId(),
                    AssignmentFallbackAction.AUTO_REJECT)).isFalse();
            var event = db.queryForMap("SELECT * FROM workflow_operation_audit WHERE process_instance_id=?", instance.getId());
            assertThat(event).containsEntry("event_type", "ASSIGNMENT_FALLBACK_SELECTED")
                    .containsEntry("task_id", task.getId()).containsEntry("tenant_code", "audit-code")
                    .containsEntry("previous_state", "UNASSIGNED").containsEntry("next_state", "AUTO_REJECT");
            tx.setRollbackOnly();
        });
        assertThat(db.queryForObject("SELECT count(*) FROM workflow_assignment_fallback_command", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM workflow_operation_audit WHERE tenant_code='audit-code'",
                Integer.class)).isOne();
    }
}
