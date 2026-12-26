package io.github.illuseahashmap.workflow.assignment.infrastructure.flowable;

import io.github.illuseahashmap.workflow.assignment.application.AssignmentRuleService;
import io.github.illuseahashmap.workflow.assignment.application.port.PersonnelResolver;
import io.github.illuseahashmap.workflow.assignment.domain.AssignmentTargetType;
import io.github.illuseahashmap.workflow.assignment.domain.NodeAssignmentRule;
import java.util.Collection;
import java.util.List;
import org.flowable.engine.delegate.DelegateExecution;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component("assigneeService")
public class FlowableAssigneeResolver {

    private static final String ASSIGNEE_SUFFIX = "_assignee";
    private static final String ASSIGNEE_LIST_SUFFIX = "_assigneeList";
    private static final String CANDIDATE_GROUP_LIST_SUFFIX = "_candidateGroupList";

    private final AssignmentRuleService assignmentRuleService;
    private final ObjectProvider<PersonnelResolver> personnelResolverProvider;
    private final AssignmentDecisionAudit decisions;

    public FlowableAssigneeResolver(AssignmentRuleService assignmentRuleService,
                                    ObjectProvider<PersonnelResolver> personnelResolverProvider) {
        this(assignmentRuleService, personnelResolverProvider, null);
    }

    @Autowired
    public FlowableAssigneeResolver(AssignmentRuleService assignmentRuleService,
                                    ObjectProvider<PersonnelResolver> personnelResolverProvider,
                                    AssignmentDecisionAudit decisions) {
        this.assignmentRuleService = assignmentRuleService;
        this.personnelResolverProvider = personnelResolverProvider;
        this.decisions = decisions;
    }

    public String getAssignee(DelegateExecution execution) {
        String taskKey = execution.getCurrentActivityId();
        Object configured = execution.getVariable(taskKey + ASSIGNEE_SUFFIX);
        if (configured != null) {
            return configured.toString();
        }
        NodeAssignmentRule rule = matchRule(execution, taskKey);
        if (rule != null) {
            List<String> assignees = rule.targetValues(AssignmentTargetType.ASSIGNEE);
            if (!assignees.isEmpty()) {
                record(execution, rule, "ASSIGNEE", false);
                return assignees.getFirst();
            }
            String fallback = rule.targetValues(AssignmentTargetType.FALLBACK_ASSIGNEE)
                    .stream().findFirst().orElse(null);
            if (fallback != null) {
                record(execution, rule, "TO_ASSIGNEE", true);
                return fallback;
            }
        }
        List<String> personnel = resolvePersonnel(execution, taskKey);
        if (!personnel.isEmpty()) {
            record(execution, rule, "PERSONNEL", true);
            return personnel.getFirst();
        }
        return null;
    }

    public String getCandidates(DelegateExecution execution) {
        String taskKey = execution.getCurrentActivityId();
        Object configured = execution.getVariable(taskKey + ASSIGNEE_LIST_SUFFIX);
        if (configured != null) {
            return join(configured);
        }
        NodeAssignmentRule rule = matchRule(execution, taskKey);
        if (rule != null) {
            List<String> candidates = rule.targetValues(AssignmentTargetType.CANDIDATE_USER);
            if (!candidates.isEmpty()) {
                record(execution, rule, "CANDIDATE_USER", false);
                return String.join(",", candidates);
            }
        }
        List<String> personnel = resolvePersonnel(execution, taskKey);
        if (!personnel.isEmpty()) {
            record(execution, rule, "PERSONNEL", true);
            return String.join(",", personnel);
        }
        return null;
    }

    public String getCandidateGroups(DelegateExecution execution) {
        String taskKey = execution.getCurrentActivityId();
        Object configured = firstNonNull(
                execution.getVariable(taskKey + CANDIDATE_GROUP_LIST_SUFFIX),
                execution.getVariable("candidateGroupList"));
        if (configured != null) {
            return join(configured);
        }
        NodeAssignmentRule rule = matchRule(execution, taskKey);
        if (rule != null) {
            List<String> groups = rule.targetValues(AssignmentTargetType.CANDIDATE_GROUP);
            if (!groups.isEmpty()) {
                record(execution, rule, "CANDIDATE_GROUP", false);
                return String.join(",", groups);
            }
        }
        return null;
    }

    public List<String> getAssigneeList(DelegateExecution execution) {
        String taskKey = execution.getCurrentActivityId();
        Object configured = firstNonNull(
                execution.getVariable(taskKey + ASSIGNEE_LIST_SUFFIX),
                execution.getVariable("assigneeList"));
        if (configured instanceof Collection<?> collection) {
            return collection.stream().map(Object::toString).filter(StringUtils::hasText).toList();
        }
        NodeAssignmentRule rule = matchRule(execution, taskKey);
        if (rule != null) {
            List<String> countersignUsers = rule.targetValues(AssignmentTargetType.COUNTERSIGN_USER);
            if (!countersignUsers.isEmpty()) {
                record(execution, rule, "COUNTERSIGN_USER", false);
                return countersignUsers;
            }
        }
        List<String> personnel = resolvePersonnel(execution, taskKey);
        if (!personnel.isEmpty()) {
            record(execution, rule, "PERSONNEL", true);
            return personnel;
        }
        return List.of();
    }

    private void record(DelegateExecution execution, NodeAssignmentRule rule, String target, boolean fallback) {
        if (decisions != null) {
            decisions.resolved(execution, rule, target, fallback);
        }
    }

    private NodeAssignmentRule matchRule(DelegateExecution execution, String taskKey) {
        String tenantId = execution.getTenantId();
        if (!StringUtils.hasText(tenantId) || !StringUtils.hasText(execution.getProcessDefinitionId())) {
            return null;
        }
        return assignmentRuleService.match(
                tenantId, execution.getProcessDefinitionId(), taskKey, execution.getVariables());
    }

    private List<String> resolvePersonnel(DelegateExecution execution, String taskKey) {
        PersonnelResolver resolver = personnelResolverProvider.getIfAvailable();
        if (resolver == null) {
            return List.of();
        }
        try {
            return normalize(resolver.resolve(
                    processDefinitionKey(execution.getProcessDefinitionId()),
                    taskKey,
                    execution.getProcessInstanceBusinessKey(),
                    execution.getVariables()));
        } catch (RuntimeException exception) {
            return List.of();
        }
    }

    private String processDefinitionKey(String processDefinitionId) {
        int separator = processDefinitionId == null ? -1 : processDefinitionId.indexOf(':');
        return separator < 0 ? processDefinitionId : processDefinitionId.substring(0, separator);
    }

    private List<String> normalize(List<String> values) {
        return values == null ? List.of()
                : values.stream().filter(StringUtils::hasText).map(String::trim).distinct().toList();
    }

    private String join(Object value) {
        if (value instanceof Collection<?> collection) {
            return String.join(",", collection.stream().map(Object::toString).toList());
        }
        return value.toString();
    }

    private Object firstNonNull(Object first, Object second) {
        return first == null ? second : first;
    }
}
