package io.github.illuseahashmap.workflow.assignment.infrastructure.flowable;

import io.github.illuseahashmap.workflow.assignment.application.AssignmentRuleService;
import io.github.illuseahashmap.workflow.assignment.domain.AssignmentFallbackAction;
import io.github.illuseahashmap.workflow.assignment.domain.AssignmentFallbackCommandRepository;
import io.github.illuseahashmap.workflow.assignment.domain.AssignmentTargetType;
import io.github.illuseahashmap.workflow.assignment.domain.NodeAssignmentRule;
import java.util.List;
import org.flowable.engine.TaskService;
import org.flowable.engine.delegate.TaskListener;
import org.flowable.identitylink.api.IdentityLink;
import org.flowable.task.service.delegate.DelegateTask;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component("assignmentFallbackTaskListener")
public class AssignmentFallbackTaskListener implements TaskListener {

    private final AssignmentRuleService assignmentRuleService;
    private final AssignmentFallbackCommandRepository fallbackCommandRepository;
    private final TaskService taskService;
    private final AssignmentDecisionAudit decisions;

    public AssignmentFallbackTaskListener(AssignmentRuleService assignmentRuleService,
                                          AssignmentFallbackCommandRepository fallbackCommandRepository,
                                          TaskService taskService) {
        this(assignmentRuleService, fallbackCommandRepository, taskService, null);
    }

    @Autowired
    public AssignmentFallbackTaskListener(AssignmentRuleService assignmentRuleService,
                                          AssignmentFallbackCommandRepository fallbackCommandRepository,
                                          TaskService taskService,
                                          AssignmentDecisionAudit decisions) {
        this.assignmentRuleService = assignmentRuleService;
        this.fallbackCommandRepository = fallbackCommandRepository;
        this.taskService = taskService;
        this.decisions = decisions;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void notify(DelegateTask delegateTask) {
        if (hasHandler(delegateTask)) {
            return;
        }
        NodeAssignmentRule rule = assignmentRuleService.match(
                delegateTask.getTenantId(),
                delegateTask.getProcessDefinitionId(),
                delegateTask.getTaskDefinitionKey(),
                delegateTask.getVariables());
        if (rule == null) {
            return;
        }
        boolean selected = switch (rule.emptyUserStrategy()) {
            case TO_ASSIGNEE -> {
                assignFallback(delegateTask, rule);
                yield true;
            }
            case AUTO_COMPLETE -> enqueue(delegateTask, AssignmentFallbackAction.AUTO_COMPLETE);
            case AUTO_REJECT -> enqueue(delegateTask, AssignmentFallbackAction.AUTO_REJECT);
        };
        if (selected && decisions != null) {
            decisions.fallback(delegateTask, rule);
        }
    }

    private boolean hasHandler(DelegateTask delegateTask) {
        if (delegateTask.getAssignee() != null && !delegateTask.getAssignee().isBlank()) {
            return true;
        }
        List<IdentityLink> identityLinks = taskService.getIdentityLinksForTask(delegateTask.getId());
        return identityLinks.stream().anyMatch(link -> "candidate".equals(link.getType()));
    }

    private void assignFallback(DelegateTask delegateTask, NodeAssignmentRule rule) {
        List<String> fallbackAssignees = rule.targetValues(AssignmentTargetType.FALLBACK_ASSIGNEE);
        if (fallbackAssignees.size() != 1) {
            throw new IllegalStateException("TO_ASSIGNEE requires exactly one fallback assignee");
        }
        delegateTask.setAssignee(fallbackAssignees.getFirst());
    }

    private boolean enqueue(DelegateTask delegateTask, AssignmentFallbackAction action) {
        if (decisions == null) {
            fallbackCommandRepository.enqueue(delegateTask.getTenantId(), delegateTask.getId(),
                    delegateTask.getProcessInstanceId(), action);
            return true;
        }
        return fallbackCommandRepository.enqueueIfAbsent(
                delegateTask.getTenantId(),
                delegateTask.getId(),
                delegateTask.getProcessInstanceId(),
                action);
    }
}
