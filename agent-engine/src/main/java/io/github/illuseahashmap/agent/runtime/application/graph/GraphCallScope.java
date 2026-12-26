package io.github.illuseahashmap.agent.runtime.application.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderException;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderPort;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderWire;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCallLifecyclePort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort;

/** Trusted synchronous call-stack context. Never supplied by wire or inherited by child threads. */
public final class GraphCallScope implements AutoCloseable {
    private static final ThreadLocal<GraphCallScope> CURRENT = new ThreadLocal<>();
    private final GraphCallLifecyclePort lifecycle;
    private final String token;
    private final AuthorizedRun run;
    private final Invocation request;
    private String budgetCallAttempt;
    private boolean dispatched;
    private boolean modelAttempted;
    private boolean returned;

    private GraphCallScope(
            GraphCallLifecyclePort lifecycle, String token, AuthorizedRun run, Invocation request) {
        require(CURRENT.get() == null);
        this.lifecycle = lifecycle;
        this.token = token;
        this.run = run;
        this.request = request;
        CURRENT.set(this);
    }

    public static GraphCallScope open(
            GraphCallLifecyclePort lifecycle, String token, AuthorizedRun run, Invocation request) {
        return new GraphCallScope(lifecycle, token, run, request);
    }

    public static void requireUnbound() {
        require(CURRENT.get() == null);
    }

    private void verify(AuthorizedRun run, Invocation request) {
        require(this.run.equals(run) && this.request.equals(request));
    }

    public static void dispatching(
            AuthorizedRun run, Invocation request, String budgetCallAttempt) {
        var scope = CURRENT.get();
        if (scope == null) {
            return;
        } // Direct gateways have no capacity envelope; deployment uses GraphCapacityGateway.
        scope.verify(run, request);
        require(!scope.dispatched);
        scope.lifecycle.dispatching(scope.token, run, request, budgetCallAttempt);
        scope.budgetCallAttempt = budgetCallAttempt;
        scope.dispatched = true;
    }

    /** A definitive rejection releases only the physical permit. It is not a model result,
     * a verdict, evidence of zero billing or a reason to restore a consumed budget attempt. */
    static ModelResult invokeModel(
            AuthorizedRun run,
            Invocation operation,
            long providerId,
            ModelProviderPort adapter,
            ModelProviderRequest request,
            GraphRunBudgetPort budget) {
        var scope = CURRENT.get();
        ModelProviderWire wire = null;
        ModelProviderResponse response;
        try {
            if (scope != null && adapter instanceof ModelProviderPort.Http http
                    && run.binding().stateSchemaVersion() == 2 && scope.lifecycle.wireEnabled()) {
                scope.verify(run, operation);
                require(scope.dispatched && !scope.returned && !scope.modelAttempted && scope.budgetCallAttempt != null
                        && "MODEL".equals(operation.kind()) && providerId > 0);
                scope.modelAttempted = true;
                wire = new ModelProviderWire(digest -> {
                    require(CURRENT.get() == scope && !scope.returned);
                    return scope.lifecycle.bindModelRequest(scope.token, run, operation,
                            scope.budgetCallAttempt, providerId, digest);
                });
                response = http.invokeBound(request, wire);
                require(wire.bound());
            } else {
                response = adapter.invoke(request);
            }
            returned(run, operation);
        } catch (RuntimeException failure) {
            // A transport can observe valid usage before the adapter rejects a malformed answer.
            // Keep that independent fact without synthesizing a return, verdict or business result.
            if (scope != null && wire != null && wire.usage() != null) {
                var usage = wire.usage();
                recordWhileFailing(failure, () -> budget.settleCall(
                        run, scope.budgetCallAttempt, usage.inputTokens(), usage.outputTokens()));
            }
            if (scope != null && failure instanceof ModelProviderException provider
                    && provider.confirmedRejection() && (wire == null || wire.bound())) {
                recordWhileFailing(failure, () -> {
                    scope.verify(run, operation);
                    require(scope.dispatched && !scope.returned);
                    scope.lifecycle.rejected(scope.token);
                    scope.returned = true;
                });
            }
            throw failure;
        }
        // Older adapters normalize absent counts to zero. A bound HTTP reply uses only the
        // complete, uncoerced pair observed on the wire, independently of SDK normalization.
        return new ModelResult(response, wire == null
                ? new ModelProviderWire.Usage(Math.max(0, response.inputTokens()), Math.max(0, response.outputTokens()))
                : wire.usage());
    }

    private static void recordWhileFailing(RuntimeException original, Runnable record) {
        try {
            record.run();
        } catch (RuntimeException unavailable) {
            if (unavailable != original) {
                original.addSuppressed(unavailable);
            }
        }
    }

    record ModelResult(ModelProviderResponse response, ModelProviderWire.Usage usage) {
        boolean settle(GraphRunBudgetPort budget, AuthorizedRun run, String attempt) {
            if (usage == null) {
                return false;
            }
            budget.settleCall(run, attempt, usage.inputTokens(), usage.outputTokens());
            return true;
        }
    }

    public static void returned(AuthorizedRun run, Invocation request) {
        var scope = CURRENT.get();
        if (scope == null) {
            return;
        }
        scope.verify(run, request);
        require(scope.dispatched && !scope.returned);
        scope.lifecycle.returned(scope.token);
        scope.returned = true;
    }

    @Override
    public void close() {
        require(CURRENT.get() == this);
        try {
            lifecycle.finished(token);
        } finally {
            CURRENT.remove();
        }
    }
}
