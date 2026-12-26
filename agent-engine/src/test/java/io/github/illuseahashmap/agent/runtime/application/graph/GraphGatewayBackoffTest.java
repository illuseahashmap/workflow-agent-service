package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.illuseahashmap.agent.definition.domain.AgentDefinitionVersion;
import io.github.illuseahashmap.agent.definition.domain.AgentDefinitionVersionRepository;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.runtime.application.AgentOutputSchemaValidator;
import io.github.illuseahashmap.agent.runtime.application.checkpoint.CheckpointContextPolicy;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Binding;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Deferred;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.InvokeRequest;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.ToolIntent;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCallCapacityPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphGatewayPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort;
import io.github.illuseahashmap.agent.runtime.interfaces.rest.GraphGatewayProtocol;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class GraphGatewayBackoffTest {
    private interface Authority extends GraphRunAuthorityPort, GraphRunBudgetPort {}

    private static final long NOW = 20_000;
    private final GraphGatewayCodec codec = new GraphGatewayCodec();

    private static Binding binding(long deadline) {
        return new Binding("tenant", 1, 2, "a".repeat(64), 2, "input:1", "subject:1", deadline, 10, 10);
    }

    @ParameterizedTest
    @CsvSource({"2000,1000", "1001,1000", "1000,999", "800,799", "2,1"})
    void onlySchedulesFutureInstantsStrictlyBeforeTheDeadline(long remaining, long delay) {
        var binding = binding(NOW + remaining);
        var wait = Deferred.afterBackoff(binding, "verify-wait:1", "QUOTA", NOW);
        assertThat(wait).isEqualTo(new Deferred("verify-wait:1", "QUOTA", NOW + delay));
        assertThat(wait.notBeforeEpochMs()).isGreaterThan(NOW).isLessThan(binding.deadlineEpochMs());
        if (remaining <= 1_000) {
            // A capped wait must never schedule the same millisecond again.
            assertThatThrownBy(() -> Deferred.afterBackoff(binding, "verify-wait:1", "QUOTA", wait.notBeforeEpochMs()))
                    .isInstanceOf(GraphGatewayException.class).hasMessage("DEADLINE_EXPIRED");
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 0, -1})
    void rejectsMissingOrExpiredRetryWindow(long remaining) {
        assertThatThrownBy(() -> Deferred.afterBackoff(binding(NOW + remaining), "child:1", "RETRY", NOW))
                .isInstanceOf(GraphGatewayException.class).hasMessage("DEADLINE_EXPIRED");
    }

    @Test
    void delayDoesNotOverflowAtTheEndOfTheEpochRange() {
        var wait = Deferred.afterBackoff(binding(Long.MAX_VALUE), "capacity:1", "QUOTA", Long.MAX_VALUE - 800);
        assertThat(wait.notBeforeEpochMs()).isEqualTo(Long.MAX_VALUE - 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"MODEL", "TOOL", "VALIDATE"})
    void deadlineReachedWhileWaitingNeverReturnsAnInvalidDispatchTime(String kind) {
        // Simulate successful admission followed by expiry while acquiring the permit or switching plans.
        var binding = binding(1);
        var tool = "TOOL".equals(kind) ? new ToolIntent("lookup", "args:1", "b".repeat(64)) : null;
        var request = new InvokeRequest(binding, 1, new Invocation(kind, "op:1", List.of(), tool));
        var run = new AuthorizedRun(binding, 1, "user", "flow", "[]", null);
        var capacity = mock(GraphCallCapacityPort.class);
        var delegate = mock(GraphGatewayPort.class);
        if ("VALIDATE".equals(kind)) {
            when(delegate.invoke("claim", request))
                    .thenThrow(new GraphGatewayException(GraphGatewayException.Code.PLAN_SWITCH_PENDING));
        }
        var gateway = new GraphCapacityGateway(delegate, (cap, submitted, generation) -> run,
                capacity, ignored -> List.of("resource"), codec);
        var response = new GraphGatewayProtocol(gateway, codec).exchange("POST",
                GraphGatewayProtocol.V2_PREFIX + "/invoke", "Bearer claim", codec.write(request));
        assertThat(response.status()).isEqualTo(409);
        assertThat(response.body()).isEqualTo(codec.write(Map.of("error_code", "DEADLINE_EXPIRED")));
        if ("VALIDATE".equals(kind)) {
            verifyNoInteractions(capacity);
        }
    }

    @Test
    void busyVerifierPreservesTheCandidateAndWaitIdentityWithoutPublishingAReceipt() {
        var binding = binding(4_000_000_000_000L);
        var operation = new Invocation("VALIDATE", "validate:1", List.of("candidate:1"), null);
        var run = new AuthorizedRun(binding, 1, "user", "flow", "[]", null);
        var authority = mock(Authority.class);
        var versions = mock(AgentDefinitionVersionRepository.class);
        var version = mock(AgentDefinitionVersion.class);
        var store = mock(GraphCognitionPort.class);
        var verifier = mock(GraphEvidenceVerifier.class);
        when(authority.authorize("claim", binding, 1)).thenReturn(run);
        when(versions.findByVersionId("tenant", 2L)).thenReturn(Optional.of(version));
        when(version.published()).thenReturn(true);
        when(version.id()).thenReturn(2L);
        when(version.tenantCode()).thenReturn("tenant");
        when(version.modelName()).thenReturn("test-model");
        when(version.outputSchema()).thenReturn("""
                {"type":"object","x-graph-memory":{"version":2},"x-graph-verification":{"version":1}}
                """);
        var candidate = new ModelProviderResponse("{}", "test-model", "id", "stop", 1, 1, 0, 1);
        when(store.history(run, operation)).thenReturn(
                new GraphCognitionPort.History("{\"input\":{}}", List.of(), candidate));
        when(verifier.verify(any(), any(), any(), any(), any(), any())).thenThrow(new GraphEvidenceVerifier.Busy());
        var json = new ObjectMapper();
        var gateway = new GraphCognitionGateway(mock(GraphToolGateway.class), authority, store, versions,
                null, null, null, null, new AgentOutputSchemaValidator(json), new CheckpointContextPolicy(8192),
                json, codec, GraphExternalEvidencePort.NONE, verifier);
        var reply = gateway.invoke("claim", new InvokeRequest(binding, 1, operation));
        assertThat(reply.receipt()).isNull();
        assertThat(reply.operationId()).isEqualTo(operation.operationId());
        assertThat(reply.deferred().reason()).isEqualTo("QUOTA");
        assertThat(reply.deferred().waitId()).isEqualTo("verify-wait:" + codec.fingerprint(operation));
        assertThat(reply.deferred().notBeforeEpochMs()).isPositive().isLessThan(binding.deadlineEpochMs());
    }
}
