package io.github.illuseahashmap.agent.runtime.application.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.EvidenceVerification.PREFIX;
import static io.github.illuseahashmap.agent.runtime.application.graph.EvidenceVerification.UNKNOWN;
import static io.github.illuseahashmap.agent.runtime.application.graph.EvidenceVerification.decide;
import static io.github.illuseahashmap.agent.runtime.application.graph.EvidenceVerification.prepare;

import io.github.illuseahashmap.agent.definition.domain.AgentDefinitionVersion;
import io.github.illuseahashmap.agent.provider.application.ModelProviderRegistry;
import io.github.illuseahashmap.agent.provider.application.port.AgentCredentialResolver;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest;
import io.github.illuseahashmap.agent.provider.domain.AgentProviderRepository;
import io.github.illuseahashmap.agent.provider.domain.AgentProviderType;
import io.github.illuseahashmap.agent.runtime.application.graph.EvidenceVerification.Packet;
import io.github.illuseahashmap.agent.runtime.application.graph.EvidenceVerification.Policy;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.InvokeRequest;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCallLifecyclePort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.History;
import io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort;
import io.github.illuseahashmap.agent.runtime.application.port.VerificationLedger;
import io.github.illuseahashmap.workflow.shared.context.ExecutionDeadline;

import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/** Internal MODEL operation. The public VALIDATE operation itself never owns a physical permit. */
public record GraphEvidenceVerifier(
        VerificationLedger ledger,
        GraphCallLifecyclePort capacity,
        Function<InvokeRequest, List<String>> resources,
        GraphRunBudgetPort budget,
        AgentProviderRepository providers,
        AgentCredentialResolver credentials,
        ModelProviderRegistry models,
        GraphExternalEvidencePort external) {
    public static final class Busy extends RuntimeException {}

    public String verify(
            AuthorizedRun run,
            AgentDefinitionVersion version,
            History history,
            String candidate,
            Policy policy,
            Runnable recheck) {
        Packet packet;
        try {
            packet = prepare(run, history, external, candidate, policy);
            GraphMemoryDeployment.requireModel(
                    run.binding().graphArtifactDigest(), policy.model(), history.memory().policy());
        } catch (GraphGatewayException invalid) {
            return "VERIFICATION_INPUT_DENIED";
        }
        var previous = ledger.lookup(run, candidate, packet.digest());
        if ("VERIFICATION_IN_FLIGHT".equals(previous)) {
            throw new Busy();
        }
        if (UNKNOWN.equals(previous)) {
            return stop(run);
        }
        if (previous != null) {
            return previous;
        }
        var provider =
                providers
                        .findById(run.binding().tenantCode(), version.providerId())
                        .filter(p -> p.enabled())
                        .orElseThrow(
                                () ->
                                        new GraphGatewayException(
                                                GraphGatewayException.Code.AUTHORITY_DENIED));
        var adapter = models.require(provider.type());
        var capabilities = adapter.capabilities(provider.baseUrl());
        if (capabilities == null || !capabilities.outputTokenLimit()) {
            budget.modelOutputLimit(run, provider.id(), policy.model(), provider.baseUrl(), false);
            return "VERIFICATION_MODEL_UNSUPPORTED";
        }
        var operation = new Invocation("MODEL", PREFIX + packet.digest(), List.of(candidate), null);
        budget.admit(run, operation);
        GraphCallScope.requireUnbound();
        capacity.recoverTracked(run, operation);
        String token =
                capacity.acquireTracked(
                                run,
                                operation,
                                () ->
                                        resources.apply(
                                                new InvokeRequest(
                                                        run.binding(),
                                                        run.generation(),
                                                        operation)))
                        .orElseThrow(Busy::new);
        try (var scope = GraphCallScope.open(capacity, token, run, operation)) {
            var race = ledger.lookup(run, candidate, packet.digest());
            if (race != null) {
                throw new Busy();
            }
            var secret =
                    provider.type() == AgentProviderType.OPENAI_COMPATIBLE
                            ? credentials.resolve(run.binding().tenantCode(), provider.id())
                            : "";
            var limits = history.memory().policy().limits();
            var request =
                    new ModelProviderRequest(
                                    provider.baseUrl(),
                                    secret,
                                    policy.model(),
                                    EvidenceVerification.prompt(policy),
                                    packet.context(),
                                    ExecutionDeadline.remainingOrNull(),
                                    UUID.randomUUID().toString(),
                                    List.of(),
                                    null)
                            .withContextBudget(
                                    limits.contextTokens(), limits.outputTokens(), limits.safetyTokens());
            request = GraphCallScope.preflightModel(
                    run, operation, provider.id(), adapter, request, budget);
            recheck.run();
            request = request.withTimeout(ExecutionDeadline.remainingOrNull());
            String call = budget.reserveCall(run, operation);
            if (!ledger.claim(run, candidate, packet.digest(), policy.model(), call)) {
                throw new Busy();
            }
            GraphCallScope.dispatchingModel(run, operation, call, provider.id(), request);
            GraphCallScope.ModelResult result;
            try {
                result = GraphCallScope.invokeModel(run, operation, provider.id(), adapter, request, budget);
            } catch (RuntimeException unknown) {
                // Even a confirmed rejection has no verification verdict. Never fabricate one.
                return stop(run);
            }
            if (!result.settle(budget, run, call)) {
                // V89 requires actual usage for a verdict. Missing accounting is not zero.
                return stop(run);
            }
            var response = result.response();
            recheck.run();
            String reason = decide(packet, response);
            String body = response.content() == null ? "" : response.content();
            ledger.finish(
                    run,
                    call,
                    reason,
                    GraphGatewayCodec.sha256(body),
                    EvidenceVerification.retainedResult(packet, response, reason));
            return reason;
        }
    }

    private String stop(AuthorizedRun run) {
        budget.stop(run, UNKNOWN);
        throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
    }
}
