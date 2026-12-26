package io.github.illuseahashmap.agent.runtime.application.dto;

import java.util.List;

public record AgentRunDetailView(
        AgentRunView run,
        AgentRunPayloadView payload,
        List<AgentRunAttemptView> attempts,
        List<AgentRunStepView> steps,
        List<AgentModelInvocationView> modelInvocations,
        List<AgentRunCheckpointView> checkpoints,
        List<AgentRunStateHistoryView> stateHistory,
        List<AgentRecoveryDecisionView> recoveryDecisions,
        java.util.Map<String, Object> graphTrace,
        List<AgentRunView> children
) {
    public AgentRunDetailView(AgentRunView run, AgentRunPayloadView payload,
            List<AgentRunAttemptView> attempts, List<AgentRunStepView> steps,
            List<AgentModelInvocationView> modelInvocations, List<AgentRunCheckpointView> checkpoints,
            List<AgentRunStateHistoryView> stateHistory, List<AgentRecoveryDecisionView> recoveryDecisions,
            java.util.Map<String, Object> graphTrace) {
        this(run, payload, attempts, steps, modelInvocations, checkpoints, stateHistory, recoveryDecisions,
                graphTrace, List.of());
    }

    public AgentRunDetailView(AgentRunView run, AgentRunPayloadView payload,
            List<AgentRunAttemptView> attempts, List<AgentRunStepView> steps,
            List<AgentModelInvocationView> modelInvocations, List<AgentRunCheckpointView> checkpoints,
            List<AgentRunStateHistoryView> stateHistory, List<AgentRecoveryDecisionView> recoveryDecisions) {
        this(run, payload, attempts, steps, modelInvocations, checkpoints, stateHistory, recoveryDecisions, null);
    }
}
