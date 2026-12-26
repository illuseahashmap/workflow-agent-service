package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.when;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderCapabilities;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderException;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderFailureKind;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderPort;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderWire;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Binding;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCallLifecyclePort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class GraphCallScopeTest {
    private static final String DIGEST = "d".repeat(64);
    private final GraphCallLifecyclePort capacity = mock(GraphCallLifecyclePort.class);
    private final GraphRunBudgetPort budget = mock(GraphRunBudgetPort.class, CALLS_REAL_METHODS);
    private final ModelProviderRequest request = new ModelProviderRequest("https://invalid.example",
            "synthetic", "model", "system", "input", Duration.ofSeconds(1), "trace");
    private final ModelProviderResponse answer = new ModelProviderResponse("ok", "model", "id", "STOP", 0, 0, 0, 2);

    private AuthorizedRun run(int schema) {
        var binding = new Binding("tenant", 10, 20, "a".repeat(64), schema, "input", "subject",
                System.currentTimeMillis() + 60000, 3, 1);
        return new AuthorizedRun(binding, 3, "user", null, "[]", "[]");
    }

    @ParameterizedTest
    @CsvSource({"model:first,true", "model:first,false", "verify-evidence:sample,true", "verify-evidence:sample,false"})
    void mainAndVerifierOnlySettleAnExplicitPair(String id, boolean usage) {
        var run = run(2);
        var operation = new Invocation("MODEL", id, List.of("input"), null);
        var adapter = mock(ModelProviderPort.Http.class);
        var external = UUID.randomUUID();
        when(capacity.wireEnabled()).thenReturn(true);
        when(capacity.bindModelRequest("token", run, operation, "attempt", 45L, DIGEST)).thenReturn(external);
        when(adapter.invokeBound(eq(request), any())).thenAnswer(call -> {
            ModelProviderWire wire = call.getArgument(1);
            assertThat(wire.bind(DIGEST)).isEqualTo(external);
            if (usage) {
                wire.observeUsage(0, 3);
            }
            return answer;
        });
        try (var ignored = GraphCallScope.open(capacity, "token", run, operation)) {
            GraphCallScope.dispatching(run, operation, "attempt");
            var result = GraphCallScope.invokeModel(run, operation, 45L, adapter, request, budget);
            assertThat(result.response()).isSameAs(answer);
            assertThat(result.settle(budget, run, "attempt")).isEqualTo(usage);
            if (usage) {
                verify(budget).settleCall(run, "attempt", 0, 3);
            } else {
                verify(budget, never()).settleCall(eq(run), eq("attempt"),
                        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong());
            }
        }
        verify(capacity).bindModelRequest("token", run, operation, "attempt", 45L, DIGEST);
        verify(capacity).returned("token");
        verify(capacity).finished("token");
        verify(adapter, never()).invoke(request);
    }

    @ParameterizedTest
    @CsvSource({"1,true,true", "2,false,true", "2,true,false"})
    void legacyStoresSchemasAndNonHttpModelsKeepTheirExistingExecution(
            int schema, boolean enabled, boolean http) {
        var run = run(schema);
        var operation = new Invocation("MODEL", "model:old", List.of("input"), null);
        ModelProviderPort adapter = http ? mock(ModelProviderPort.Http.class) : mock(ModelProviderPort.class);
        when(capacity.wireEnabled()).thenReturn(enabled);
        when(adapter.invoke(request)).thenReturn(answer);
        try (var ignored = GraphCallScope.open(capacity, "token", run, operation)) {
            GraphCallScope.dispatching(run, operation, schema == 1 ? null : "attempt");
            var result = GraphCallScope.invokeModel(run, operation, 45L, adapter, request, budget);
            assertThat(result.settle(budget, run, "attempt")).isTrue();
        }
        verify(adapter).invoke(request);
        verify(budget).settleCall(run, "attempt", 0, 0);
        verify(capacity, never()).bindModelRequest(any(), any(), any(), any(), eq(45L), any());
    }

    @ParameterizedTest
    @CsvSource({"model:first,true", "model:first,false", "verify-evidence:sample,true", "verify-evidence:sample,false"})
    void observedUsageSurvivesAdapterFailureWithoutManufacturingAnOutcome(String id, boolean ledgerFails) {
        var run = run(2);
        var operation = new Invocation("MODEL", id, List.of("input"), null);
        var adapter = mock(ModelProviderPort.Http.class);
        var failure = new ModelProviderException("PROVIDER_INVALID_RESPONSE",
                ModelProviderFailureKind.PERMANENT, "Missing choices");
        var outage = new IllegalStateException("ledger unavailable");
        when(capacity.wireEnabled()).thenReturn(true);
        when(capacity.bindModelRequest("token", run, operation, "attempt", 45L, DIGEST)).thenReturn(UUID.randomUUID());
        when(adapter.invokeBound(eq(request), any())).thenAnswer(call -> {
            ModelProviderWire wire = call.getArgument(1);
            wire.bind(DIGEST);
            wire.observeUsage(19, 8);
            throw failure;
        });
        if (ledgerFails) {
            doThrow(outage).when(budget).settleCall(run, "attempt", 19, 8);
        }
        try (var ignored = GraphCallScope.open(capacity, "token", run, operation)) {
            GraphCallScope.dispatching(run, operation, "attempt");
            assertThatThrownBy(() -> GraphCallScope.invokeModel(run, operation, 45L, adapter, request, budget))
                    .isSameAs(failure);
        }
        if (ledgerFails) {
            assertThat(failure.getSuppressed()).containsExactly(outage);
        } else {
            assertThat(failure.getSuppressed()).isEmpty();
        }
        verify(budget).settleCall(run, "attempt", 19, 8);
        verify(capacity, never()).returned("token");
        verify(capacity, never()).rejected("token");
        verify(capacity).finished("token");
    }

    @ParameterizedTest
    @CsvSource({"model:reply,0,31", "verify-evidence:sample,15,15", "summary:sample,60,31", "route:1,31,31"})
    void preparedLimitUsesActualModelAndCannotBeEnlargedBeforeSending(String id, int existing, int expected) {
        var run = run(2);
        var op = new Invocation("MODEL", id, List.of("input"), null);
        var adapter = mock(ModelProviderPort.Http.class);
        when(adapter.capabilities(request.baseUrl())).thenReturn(
                new ModelProviderCapabilities("test", false, false, false, true));
        when(capacity.wireEnabled()).thenReturn(true);
        when(budget.modelOutputLimit(run, 45L, "model", request.baseUrl(), true)).thenReturn(31);
        var original = existing == 0 ? request : request.withContextBudget(512, existing, 32);
        try (var ignored = GraphCallScope.open(capacity, "token", run, op)) {
            var priced = GraphCallScope.preflightModel(run, op, 45L, adapter, original, budget);
            var terms = new ModelProviderWire.Terms("model", expected);
            assertThat(priced.maximumOutputTokens()).isEqualTo(expected);
            assertThat(priced.contextWindow()).isEqualTo(original.contextWindow());
            verify(adapter).preflightBudgeted(priced, terms);
            assertThatThrownBy(() -> GraphCallScope.dispatchingModel(
                    run, op, "attempt", 45L, priced.withMaximumOutputTokens(expected + 1)))
                    .isInstanceOf(GraphGatewayException.class);
            assertThatThrownBy(() -> GraphCallScope.dispatching(run, op, "attempt"))
                    .isInstanceOf(GraphGatewayException.class);
            var actual = priced.withTimeout(Duration.ofMillis(500));
            GraphCallScope.dispatchingModel(run, op, "attempt", 45L, actual);
            verify(capacity).dispatchingModel("token", run, op, "attempt", 45L, "model", expected);
            assertThatThrownBy(() -> GraphCallScope.invokeModel(run, op, 45L, adapter, priced, budget))
                    .isInstanceOf(GraphGatewayException.class);
            assertThatThrownBy(() -> GraphCallScope.invokeModel(run, op, 46L, adapter, actual, budget))
                    .isInstanceOf(GraphGatewayException.class);
            when(capacity.bindModelRequest("token", run, op, "attempt", 45L, DIGEST)).thenReturn(UUID.randomUUID());
            when(adapter.invokeBound(eq(actual), any())).thenAnswer(call -> {
                ModelProviderWire wire = call.getArgument(1);
                assertThat(wire.terms()).isEqualTo(terms);
                wire.bind(DIGEST);
                return answer;
            });
            GraphCallScope.invokeModel(run, op, 45L, adapter, actual, budget);
            verify(adapter, never()).invoke(any());
        }
    }

    @ParameterizedTest
    @CsvSource({"false,true,true", "true,false,true", "true,true,false"})
    void rejectsUnmeteredSendsBeforePreflightOrAdapterCall(boolean http, boolean enabled, boolean cap) {
        var run = run(2);
        var op = new Invocation("MODEL", "model:metered", List.of("input"), null);
        ModelProviderPort adapter = http ? mock(ModelProviderPort.Http.class) : mock(ModelProviderPort.class);
        when(adapter.capabilities(request.baseUrl())).thenReturn(
                new ModelProviderCapabilities("test", false, false, false, cap));
        when(capacity.wireEnabled()).thenReturn(enabled);
        when(budget.modelOutputLimit(run, 45L, "model", request.baseUrl(), false))
                .thenThrow(new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED));
        try (var ignored = GraphCallScope.open(capacity, "token", run, op)) {
            assertThatThrownBy(() -> GraphCallScope.preflightModel(run, op, 45L, adapter, request, budget))
                    .hasMessage("RUN_STOPPED");
            assertThatThrownBy(() -> GraphCallScope.invokeModel(run, op, 45L, adapter, request, budget))
                    .hasMessage("RUN_STOPPED");
        }
        assertThatThrownBy(() -> GraphCallScope.invokeModel(run, op, 45L, adapter, request, budget))
                .hasMessage("RUN_STOPPED");
        verify(adapter, never()).preflight(any());
        verify(adapter, never()).invoke(any());
    }

    @Test
    void pricingNeverEnlargesTheImplicitProviderDefault() {
        var run = run(2);
        var op = new Invocation("MODEL", "model:default", List.of("input"), null);
        var adapter = mock(ModelProviderPort.Http.class);
        when(adapter.capabilities(request.baseUrl())).thenReturn(
                new ModelProviderCapabilities("test", false, false, false, true));
        when(adapter.defaultOutputLimit()).thenReturn(java.util.OptionalInt.of(19));
        when(capacity.wireEnabled()).thenReturn(true);
        when(budget.modelOutputLimit(run, 45L, "model", request.baseUrl(), true)).thenReturn(31);
        try (var ignored = GraphCallScope.open(capacity, "token", run, op)) {
            var priced = GraphCallScope.preflightModel(run, op, 45L, adapter, request, budget);
            assertThat(priced.maximumOutputTokens()).isEqualTo(19);
            verify(adapter).preflightBudgeted(priced, new ModelProviderWire.Terms("model", 19));
        }
    }

    @Test
    void ambiguousCallCannotUseTheSamePermitForASecondWire() {
        var run = run(2);
        var op = new Invocation("MODEL", "model:ambiguous", List.of("input"), null);
        var adapter = mock(ModelProviderPort.Http.class);
        when(capacity.wireEnabled()).thenReturn(true);
        when(capacity.bindModelRequest("token", run, op, "attempt", 45L, DIGEST)).thenReturn(UUID.randomUUID());
        when(adapter.invokeBound(eq(request), any())).thenAnswer(call -> {
            ModelProviderWire wire = call.getArgument(1);
            wire.bind(DIGEST);
            throw new IllegalStateException("outcome unknown");
        });
        try (var ignored = GraphCallScope.open(capacity, "token", run, op)) {
            GraphCallScope.dispatching(run, op, "attempt");
            assertThatThrownBy(() -> GraphCallScope.invokeModel(run, op, 45L, adapter, request, budget))
                    .hasMessage("outcome unknown");
            assertThatThrownBy(() -> GraphCallScope.invokeModel(run, op, 45L, adapter, request, budget))
                    .isInstanceOf(GraphGatewayException.class);
        }
        verify(adapter).invokeBound(eq(request), any());
        verify(capacity, never()).returned("token");
        verify(capacity).finished("token");
    }

    @Test
    void optedInAdapterCannotReturnAnUnboundSuccess() {
        var run = run(2);
        var op = new Invocation("MODEL", "model:unbound", List.of("input"), null);
        var adapter = mock(ModelProviderPort.Http.class);
        when(capacity.wireEnabled()).thenReturn(true);
        when(adapter.invokeBound(eq(request), any())).thenReturn(answer);
        try (var ignored = GraphCallScope.open(capacity, "token", run, op)) {
            GraphCallScope.dispatching(run, op, "attempt");
            assertThatThrownBy(() -> GraphCallScope.invokeModel(run, op, 45L, adapter, request, budget))
                    .isInstanceOf(GraphGatewayException.class);
        }
        verify(capacity, never()).returned("token");
        verify(capacity).finished("token");
    }
}
