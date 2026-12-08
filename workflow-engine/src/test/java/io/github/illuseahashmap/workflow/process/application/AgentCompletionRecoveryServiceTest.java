package io.github.illuseahashmap.workflow.process.application;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.workflow.process.application.dto.AgentCompletionCommand;
import io.github.illuseahashmap.workflow.process.application.port.AgentCompletionRunPort;
import io.github.illuseahashmap.workflow.process.application.port.AgentWorkflowExecutionPort;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

class AgentCompletionRecoveryServiceTest {

    private final AgentCompletionRunPort runPort = mock(AgentCompletionRunPort.class);
    private final AgentWorkflowExecutionPort executionPort = mock(AgentWorkflowExecutionPort.class);
    private final AgentCompletionRecoveryService service =
            new AgentCompletionRecoveryService(
                    runPort, executionPort, new AgentOutputMappingResolver(new ObjectMapper()));

    @Test
    void resumesMatchingCurrentAttemptAndMapsOutput() {
        var command = new AgentCompletionCommand("tenant-a", 10, 20, "activation-a", "trace-a");
        when(runPort.lockCompletedRun("tenant-a", 10)).thenReturn(Optional.of(run(20L)));
        when(executionPort.lockWaitingExecution("process-a", "execution-a", "agent-task"))
                .thenReturn(
                        Optional.of(
                                new AgentWorkflowExecutionPort.WaitingExecution(
                                        "execution-a", "agent-task", "activation-a")));

        service.recover(command);

        verify(executionPort).removeLocalVariable("execution-a", "agentRunErrorCode");
        verify(executionPort)
                .trigger(
                        "execution-a",
                        Map.of(
                                "agentRunId",
                                10L,
                                "agentRunStatus",
                                "SUCCEEDED",
                                "agentResultStatus",
                                "SUCCESS",
                                "agentReviewRequired",
                                false,
                                "decision",
                                "APPROVE"));
        verify(runPort).markWorkflowHandled("tenant-a", 10);
    }

    @Test
    void routesFailedRunToBpmnHumanReviewBranch() {
        var command = new AgentCompletionCommand("tenant-a", 10, 20, "activation-a", "trace-a");
        when(runPort.lockCompletedRun("tenant-a", 10))
                .thenReturn(Optional.of(failedRun("MANUAL_REVIEW")));
        when(executionPort.lockWaitingExecution("process-a", "execution-a", "agent-task"))
                .thenReturn(
                        Optional.of(
                                new AgentWorkflowExecutionPort.WaitingExecution(
                                        "execution-a", "agent-task", "activation-a")));

        service.recover(command);

        verify(executionPort)
                .trigger(
                        "execution-a",
                        Map.of(
                                "agentRunId",
                                10L,
                                "agentRunStatus",
                                "FAILED",
                                "agentResultStatus",
                                "PARTIAL",
                                "agentRunErrorCode",
                                "AGENT_RESULT_PARTIAL",
                                "agentReviewRequired",
                                true));
        verify(runPort).markWorkflowHandled("tenant-a", 10);
    }

    @Test
    void keepsFailedRunAtAgentActivityForOperationsPolicy() {
        var command = new AgentCompletionCommand("tenant-a", 10, 20, "activation-a", "trace-a");
        when(runPort.lockCompletedRun("tenant-a", 10))
                .thenReturn(Optional.of(failedRun("HOLD_FOR_OPERATIONS")));
        when(executionPort.lockWaitingExecution("process-a", "execution-a", "agent-task"))
                .thenReturn(
                        Optional.of(
                                new AgentWorkflowExecutionPort.WaitingExecution(
                                        "execution-a", "agent-task", "activation-a")));

        service.recover(command);

        verify(executionPort)
                .setLocalVariables(
                        "execution-a",
                        Map.of(
                                "agentRunId",
                                10L,
                                "agentRunStatus",
                                "FAILED",
                                "agentResultStatus",
                                "PARTIAL",
                                "agentRunErrorCode",
                                "AGENT_RESULT_PARTIAL",
                                "agentReviewRequired",
                                false));
        verify(executionPort, never())
                .trigger(eq("execution-a"), org.mockito.ArgumentMatchers.anyMap());
        verify(runPort).markWorkflowHandled("tenant-a", 10);
    }

    @Test
    void ignoresLateAttemptWithoutTouchingFlowable() {
        var command = new AgentCompletionCommand("tenant-a", 10, 19, "activation-a", "trace-a");
        when(runPort.lockCompletedRun("tenant-a", 10)).thenReturn(Optional.of(run(20L)));

        service.recover(command);

        verify(executionPort, never())
                .trigger(eq("execution-a"), org.mockito.ArgumentMatchers.anyMap());
        verify(runPort, never()).markWorkflowHandled("tenant-a", 10);
    }

    @Test
    void queuedDeadlineWithoutAttemptRoutesToManualReview() {
        when(runPort.lockCompletedRun("tenant-a", 10))
                .thenReturn(
                        Optional.of(
                                new AgentCompletionRunPort.CompletedAgentRun(
                                        10,
                                        "tenant-a",
                                        "process-a",
                                        "execution-a",
                                        "agent-task",
                                        "activation-a",
                                        null,
                                        "TIMED_OUT",
                                        "FAILED",
                                        "AGENT_DEADLINE_EXCEEDED",
                                        null,
                                        "{}",
                                        "MANUAL_REVIEW")));
        when(executionPort.lockWaitingExecution("process-a", "execution-a", "agent-task"))
                .thenReturn(
                        Optional.of(
                                new AgentWorkflowExecutionPort.WaitingExecution(
                                        "execution-a", "agent-task", "activation-a")));
        service.recover(new AgentCompletionCommand("tenant-a", 10, 0, "activation-a", "trace"));
        verify(executionPort)
                .trigger(
                        "execution-a",
                        Map.of(
                                "agentRunId",
                                10L,
                                "agentRunStatus",
                                "TIMED_OUT",
                                "agentResultStatus",
                                "FAILED",
                                "agentRunErrorCode",
                                "AGENT_DEADLINE_EXCEEDED",
                                "agentReviewRequired",
                                true));
        verify(runPort).markWorkflowHandled("tenant-a", 10);
    }

    @Test
    void missingAttemptCannotApproveSuccessOrMatchInventedAttempt() {
        when(runPort.lockCompletedRun("tenant-a", 10)).thenReturn(Optional.of(run(null)));
        service.recover(new AgentCompletionCommand("tenant-a", 10, 0, "activation-a", "trace"));
        service.recover(new AgentCompletionCommand("tenant-a", 10, 20, "activation-a", "trace"));
        verify(executionPort, never())
                .lockWaitingExecution(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void queuedCancellationWithoutAttemptStillHandsOffToHuman() {
        var run = new AgentCompletionRunPort.CompletedAgentRun(10, "tenant-a", "process-a", "execution-a",
                "agent-task", "activation-a", null, "CANCELLED", "FAILED", "OPERATOR_CANCELLED", null, "{}", "MANUAL_REVIEW");
        when(runPort.lockCompletedRun("tenant-a", 10)).thenReturn(Optional.of(run));
        when(executionPort.lockWaitingExecution("process-a", "execution-a", "agent-task"))
                .thenReturn(Optional.of(new AgentWorkflowExecutionPort.WaitingExecution("execution-a", "agent-task", "activation-a")));
        service.recover(new AgentCompletionCommand("tenant-a", 10, 0, "activation-a", "trace"));
        verify(executionPort).trigger("execution-a", Map.of("agentRunId", 10L, "agentRunStatus", "CANCELLED",
                "agentResultStatus", "FAILED", "agentRunErrorCode", "OPERATOR_CANCELLED", "agentReviewRequired", true));
        verify(runPort).markWorkflowHandled("tenant-a", 10);
    }

    private AgentCompletionRunPort.CompletedAgentRun run(Long attemptId) {
        return new AgentCompletionRunPort.CompletedAgentRun(
                10,
                "tenant-a",
                "process-a",
                "execution-a",
                "agent-task",
                "activation-a",
                attemptId,
                "SUCCEEDED",
                "SUCCESS",
                null,
                "{\"content\":{\"result\":\"APPROVE\"}}",
                "{\"result\":\"decision\"}",
                "HOLD_FOR_OPERATIONS");
    }

    private AgentCompletionRunPort.CompletedAgentRun failedRun(String processFailurePolicy) {
        return new AgentCompletionRunPort.CompletedAgentRun(
                10,
                "tenant-a",
                "process-a",
                "execution-a",
                "agent-task",
                "activation-a",
                20L,
                "FAILED",
                "PARTIAL",
                "AGENT_RESULT_PARTIAL",
                null,
                "{}",
                processFailurePolicy);
    }
}
