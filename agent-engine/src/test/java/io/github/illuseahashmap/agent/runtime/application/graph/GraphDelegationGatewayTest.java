package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.AgentOutputSchemaValidator;
import io.github.illuseahashmap.agent.runtime.application.AgentToolRegistry;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Binding;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.InvokeRequest;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.ToolIntent;
import io.github.illuseahashmap.agent.runtime.application.impl.DelegationAgentTool;
import io.github.illuseahashmap.agent.runtime.application.port.AgentTool;
import io.github.illuseahashmap.agent.runtime.application.port.AgentToolExecutionAuditRepository;
import io.github.illuseahashmap.agent.runtime.application.port.AgentToolPolicyRepository;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCallCapacityPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphDelegationPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphDelegationPort.Outcome;
import io.github.illuseahashmap.agent.runtime.application.port.GraphReferencePort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailure;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailureCategory;
import io.github.illuseahashmap.agent.runtime.domain.ResultStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GraphDelegationGatewayTest {
    private interface Authority extends GraphRunAuthorityPort, GraphRunBudgetPort {}
    private static final String OP = "intent:00000000-0000-0000-0000-000000000001";
    private static final String CODE = DelegationAgentTool.CODE;
    private static final String ARGS = "{\"expert\":\"repair\"}";
    private final GraphGatewayCodec codec = new GraphGatewayCodec();
    private final Binding binding = new Binding("tenant", 1, 2, "a".repeat(64), 2,
            "input:1", "subject:1", 4_000_000_000_000L, 10, 20);
    private final Invocation intent = new Invocation("TOOL", OP, List.of(),
            new ToolIntent(CODE, OP, GraphGatewayCodec.sha256(ARGS)));
    private final AuthorizedRun parent = new AuthorizedRun(binding, 1, "user", "flow", "[\"delegate_agent\"]", null);
    private final InvokeRequest request = new InvokeRequest(binding, 1, intent);
    private final GraphDelegationPort port = mock(GraphDelegationPort.class);
    private final Authority authority = mock(Authority.class);
    private final GraphCallCapacityPort capacity = mock(GraphCallCapacityPort.class);
    private final GraphReferencePort refs = mock(GraphReferencePort.class);
    private final GraphCapacityGateway gateway;
    private final AgentToolRegistry registry;
    private final AgentTool knowledge = mock(AgentTool.class);
    private AgentToolExecutionAuditRepository.Audit childAudit;
    private AgentToolExecutionAuditRepository.Audit saved;

    GraphDelegationGatewayTest() {
        var mapper = new ObjectMapper();
        var tool = new DelegationAgentTool(() -> port, this::registry);
        when(knowledge.name()).thenReturn("knowledge_search");
        when(knowledge.inputSchema()).thenReturn("{\"type\":\"object\"}");
        when(knowledge.readOnly()).thenReturn(true);
        registry = new AgentToolRegistry(List.of(tool, knowledge), AgentToolPolicyRepository.ALLOW_ALL,
                new AgentToolExecutionAuditRepository() {
                    public Optional<Audit> findByIdempotencyKey(String tenant, String code, String key) {
                        return Optional.ofNullable(saved);
                    }
                    public List<Audit> findSucceededByRun(String tenant, long runId, Set<String> keys) {
                        if (runId == 3 && childAudit != null) {
                            return List.of(childAudit);
                        }
                        return runId == 1 && saved != null ? List.of(saved) : List.of();
                    }
                    public void save(Audit row) {
                        assertThat(saved).isNull();
                        saved = row;
                    }
                }, new AgentOutputSchemaValidator(mapper), mapper);
        when(authority.authorize("claim", binding, 1)).thenReturn(parent);
        when(refs.arguments(parent, intent)).thenReturn(new GraphReferencePort.Arguments(
                codec.fingerprint(binding), OP, CODE, GraphGatewayCodec.sha256(ARGS), ARGS));
        when(refs.recordReceipt(eq(parent), eq(intent), eq("1:" + OP + ":" + CODE), any()))
                .thenReturn("receipt:one");
        when(port.childContext(any(), eq(3L), eq(OP), eq("repair"), any(), any()))
                .thenReturn(new AgentTool.ResultAccessContext("tenant", 4L, "user", "[]", null, 3));
        gateway = new GraphCapacityGateway(new GraphToolGateway(authority, refs, registry, codec),
                authority, capacity, ignored -> { throw new AssertionError(); }, codec);
    }

    private AgentToolRegistry registry() { return registry; }

    @ParameterizedTest @ValueSource(longs = {800, 1})
    void childWaitStopsWhenThereIsNoFutureRetrySlot(long remaining) {
        var now = Instant.ofEpochMilli(binding.deadlineEpochMs() - remaining);
        var tools = new GraphToolGateway(authority, refs, registry, codec, Clock.fixed(now, ZoneOffset.UTC), () -> 0L);
        when(port.delegate(parent, intent, "repair")).thenReturn(new Outcome(3, "repair", "WAITING", null));
        if (remaining == 1) {
            assertThatThrownBy(() -> tools.invoke("claim", request))
                    .isInstanceOf(GraphGatewayException.class).hasMessage("DEADLINE_EXPIRED");
        } else {
            var wait = tools.invoke("claim", request).deferred();
            assertThat(wait.notBeforeEpochMs()).isEqualTo(binding.deadlineEpochMs() - 1);
            assertThat(wait.reason()).isEqualTo("RETRY");
        }
        verify(port).delegate(parent, intent, "repair");
        assertThat(saved).isNull();
    }

    @Test void waitingDoesNotPublishOrClaimPhysicalCapacityAndReplayReauthorizes() {
        when(port.delegate(parent, intent, "repair"))
                .thenReturn(new Outcome(3, "repair", "WAITING", null))
                .thenReturn(new Outcome(3, "repair", "SUCCEEDED", "{\"ready\":true}"));
        var wait = gateway.invoke("claim", request);
        assertThat(wait.deferred().waitId()).isEqualTo("child:" + GraphGatewayCodec.sha256(OP));
        assertThat(wait.receipt()).isNull();
        assertThat(saved).isNull();
        var reply = gateway.invoke("claim", request);
        assertThat(reply.receipt().receiptRef()).isEqualTo("receipt:one");
        assertThat(saved.output()).contains("\"content\":{\"ready\":true}");
        assertThat(gateway.invoke("claim", request)).isEqualTo(reply);
        verify(port, times(2)).delegate(parent, intent, "repair");
        verify(authority, times(2)).admit(parent, intent);
        verify(authority, never()).reserveCall(any(), any());
        verifyNoInteractions(capacity);

        when(port.childContext(any(), eq(3L), eq(OP), eq("repair"), any(), any()))
                .thenThrow(new GraphGatewayException(GraphGatewayException.Code.AUTHORITY_DENIED));
        when(authority.toolFailed(parent, intent, null, "AGENT_TOOL_NOT_AUTHORIZED", false)).thenReturn(true);
        assertThatThrownBy(() -> gateway.invoke("claim", request))
                .isInstanceOf(GraphGatewayException.class).hasMessage("RUN_STOPPED");
    }

    private AgentTool.ResultAccessContext specialistWithEvidence() {
        var child = new AgentTool.ResultAccessContext("tenant", 4L, "user",
                "[\"knowledge_search\"]", "[\"knowledge_search\"]", 3);
        when(port.childContext(any(), eq(3L), eq(OP), eq("repair"), any(), any())).thenReturn(child);
        childAudit = new AgentToolExecutionAuditRepository.Audit("tenant", "knowledge_search",
                "3:" + OP + ":knowledge_search", "hash", "SUCCEEDED", "{\"continuation\":{}}",
                null, "trace", java.time.Instant.now());
        return child;
    }

    @Test void rechecksSpecialistEvidenceUnderParentIdentityOnEveryDelivery() {
        var child = specialistWithEvidence();
        when(port.delegate(parent, intent, "repair"))
                .thenReturn(new Outcome(3, "repair", "SUCCEEDED", "{\"ready\":true}"));
        assertThat(gateway.invoke("claim", request).receipt()).isNotNull();
        verify(knowledge, atLeastOnce()).validateDelegatedResultAccess(child, 1L, childAudit.output());
        verify(knowledge, never()).validateResultAccess(any(), any());
        String revoked = "KNOWLEDGE_RESULT_ACCESS_REVOKED";
        doThrow(new AgentExecutionException(new AgentFailure(revoked, AgentFailureCategory.RESULT_POLICY,
                false, ResultStatus.REJECTED, "Revoked specialist evidence")))
                .when(knowledge).validateDelegatedResultAccess(child, 1L, childAudit.output());
        when(authority.toolFailed(parent, intent, null, revoked, false)).thenReturn(true);
        assertThatThrownBy(() -> gateway.invoke("claim", request))
                .isInstanceOf(GraphGatewayException.class).hasMessage("RUN_STOPPED");
        verify(port, times(1)).delegate(parent, intent, "repair");
    }

    @ParameterizedTest @ValueSource(strings = {"TIMED_OUT", "NOT_APPLICABLE", "FAILED"})
    void onlyPreservesFailedEnvelopeWithoutEvidence(String status) {
        specialistWithEvidence();
        when(port.delegate(parent, intent, "repair")).thenReturn(new Outcome(3, "repair", status, null));
        assertThat(gateway.invoke("claim", request).receipt()).isNotNull();
        assertThat(saved.output()).contains("\"status\":\"" + status + "\"", "\"content\":null");
        verify(knowledge, never()).validateDelegatedResultAccess(any(), org.mockito.ArgumentMatchers.anyLong(), any());
        verify(knowledge, never()).validateResultAccess(any(), any());
    }

    @ParameterizedTest @ValueSource(strings = {"TOOL_BUDGET_EXHAUSTED", "DEADLINE_EXPIRED"})
    void reserveExhaustionTriggersADurableStop(String reason) {
        when(port.delegate(parent, intent, "repair"))
                .thenThrow(new GraphGatewayException(GraphGatewayException.Code.valueOf(reason)));
        when(authority.toolFailed(parent, intent, null, "AGENT_DELEGATION_BUDGET_EXHAUSTED", false))
                .thenReturn(true);
        assertThatThrownBy(() -> gateway.invoke("claim", request))
                .isInstanceOf(GraphGatewayException.class).hasMessage("RUN_STOPPED");
        assertThat(saved).isNull();
    }

    @Test void recursiveAndDirectNativeCallsAreRejected() {
        when(port.delegate(parent, intent, "repair"))
                .thenReturn(new Outcome(3, "repair", "SUCCEEDED", "{\"ready\":true}"));
        when(port.childContext(any(), eq(3L), eq(OP), eq("repair"), any(), any()))
                .thenReturn(new AgentTool.ResultAccessContext("tenant", 4L, "user", "[\"delegate_agent\"]", null, 3));
        assertThatThrownBy(() -> gateway.invoke("claim", request))
                .isInstanceOf(GraphGatewayException.class).hasMessage("TOOL_REJECTED");
        assertThatThrownBy(() -> registry.execute("tenant", CODE,
                new AgentTool.Request("tenant", Map.of("expert", "repair"), Duration.ofSeconds(5), "trace")))
                .isInstanceOf(AgentExecutionException.class);
        assertThat(saved).isNull();
    }
}
