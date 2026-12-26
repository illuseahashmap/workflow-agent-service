package io.github.illuseahashmap.agent.runtime.application.dto;

import io.github.illuseahashmap.agent.runtime.domain.AgentRunStatus;
import io.github.illuseahashmap.agent.runtime.domain.ResultStatus;
import java.time.OffsetDateTime;

public record AgentRunView(
        long id,
        String agentCode,
        String agentName,
        int agentVersion,
        AgentRunStatus status,
        ResultStatus resultStatus,
        String processInstanceId,
        String activityId,
        String errorCode,
        String traceId,
        OffsetDateTime deadlineAt,
        OffsetDateTime startedAt,
        OffsetDateTime completedAt,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        String triggerType,
        Long parentRunId,
        String delegationExpert,
        String executionBackend,
        String delegationOutcome,
        boolean delegationReceived
) {
    public AgentRunView(long id, String agentCode, String agentName, int agentVersion, AgentRunStatus status,
            ResultStatus resultStatus, String processInstanceId, String activityId, String errorCode,
            String traceId, OffsetDateTime deadlineAt, OffsetDateTime startedAt, OffsetDateTime completedAt,
            OffsetDateTime createdAt, OffsetDateTime updatedAt, String triggerType, Long parentRunId,
            String delegationExpert) {
        this(id, agentCode, agentName, agentVersion, status, resultStatus, processInstanceId, activityId,
                errorCode, traceId, deadlineAt, startedAt, completedAt, createdAt, updatedAt, triggerType,
                parentRunId, delegationExpert, null, null, false);
    }

    public AgentRunView(long id, String agentCode, String agentName, int agentVersion, AgentRunStatus status,
            ResultStatus resultStatus, String processInstanceId, String activityId, String errorCode,
            String traceId, OffsetDateTime deadlineAt, OffsetDateTime startedAt, OffsetDateTime completedAt,
            OffsetDateTime createdAt, OffsetDateTime updatedAt) {
        this(id, agentCode, agentName, agentVersion, status, resultStatus, processInstanceId, activityId,
                errorCode, traceId, deadlineAt, startedAt, completedAt, createdAt, updatedAt, null, null, null);
    }
}
