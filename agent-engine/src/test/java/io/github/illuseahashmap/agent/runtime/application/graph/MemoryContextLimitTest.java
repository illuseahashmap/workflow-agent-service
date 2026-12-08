package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Binding;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.InvokeRequest;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.ToolFact;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort;

import org.junit.jupiter.api.Test;

import java.util.List;

class MemoryContextLimitTest {
    @Test
    void oversizedOriginalHistoryUsesContextDenialBeforeAssembly() {
        var output = "a".repeat(RunMemoryContent.MAX_SOURCE_BYTES + 1);
        var fact = new ToolFact("r:1", "lookup", "{}", output, GraphGatewayCodec.sha256(output));
        var memory =
                new GraphMemory.Context(
                        new GraphMemory.Policy(
                                2,
                                512,
                                1024,
                                new GraphMemory.Limits(32768, 1024, 512, 2, 2, 8192, 2)),
                        null,
                        null);
        assertThatThrownBy(() -> memory.view(List.of(fact), new GraphGatewayCodec()))
                .isInstanceOf(GraphGatewayException.class)
                .hasMessage("CONTEXT_DENIED");
        var history =
                new GraphCognitionPort.History(
                        "{}", List.of(fact), null, null, null, memory, null, null);
        assertThatThrownBy(
                        () ->
                                MemoryContextAssembler.assemble(
                                        "system", "input", history, false, new GraphGatewayCodec()))
                .isInstanceOf(GraphGatewayException.class)
                .hasMessage("CONTEXT_DENIED");
    }

    @Test
    void preflightContextDenialPersistsStopBeforeProviderOrCapacityUse() {
        var binding =
                new Binding(
                        "tenant",
                        1,
                        1,
                        "a".repeat(64),
                        2,
                        "input:1",
                        "subject:1",
                        System.currentTimeMillis() + 60000,
                        10,
                        10);
        var request =
                new InvokeRequest(
                        binding, 1, new Invocation("MODEL", "model:1", List.of("input:1"), null));
        var run = new AuthorizedRun(binding, 1, "user", null, "[]", "[]");
        var authority =
                mock(
                        GraphRunAuthorityPort.class,
                        withSettings().extraInterfaces(GraphRunBudgetPort.class));
        var store = mock(GraphCognitionPort.class);
        when(authority.authorize("capability", binding, 1)).thenReturn(run);
        when(store.history(run, request.request()))
                .thenThrow(new GraphGatewayException(GraphGatewayException.Code.CONTEXT_DENIED));
        var gateway =
                new GraphCognitionGateway(
                        null,
                        authority,
                        store,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        new GraphGatewayCodec());
        assertThatThrownBy(() -> gateway.preflight("capability", request))
                .isInstanceOf(GraphGatewayException.class)
                .hasMessage("RUN_STOPPED");
        verify((GraphRunBudgetPort) authority).stop(run, "GRAPH_CONTEXT_DENIED");
    }
}
