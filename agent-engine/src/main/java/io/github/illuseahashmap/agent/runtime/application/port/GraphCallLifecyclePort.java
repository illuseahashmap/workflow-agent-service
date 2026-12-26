package io.github.illuseahashmap.agent.runtime.application.port;

import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** Physical envelope facts, independent of model normalization and business acceptance. */
public interface GraphCallLifecyclePort extends GraphCallCapacityPort {
    Optional<String> acquireTracked(AuthorizedRun run, Invocation request, Supplier<List<String>> resources);
    /** Must commit before entering an external adapter. Released permits cannot dispatch. */
    void dispatching(String token, AuthorizedRun run, Invocation request, String budgetCallAttempt);
    /** Metered stores must reserve the frozen price and token allowance before recording dispatch. */
    default void dispatchingModel(
            String token, AuthorizedRun run, Invocation operation, String budgetCallAttempt,
            long providerId, String model, Integer outputLimit) {
        dispatching(token, run, operation, budgetCallAttempt);
    }
    /** Only upgraded stores may opt into a durable, single-send HTTP binding. */
    default boolean wireEnabled() { return false; }

    default UUID bindModelRequest(String token, AuthorizedRun run, Invocation operation,
                                  String budgetCallAttempt, long providerId, String bodySha256) {
        throw new GraphGatewayException(GraphGatewayException.Code.AUTHORITY_DENIED);
    }

    /** Trusted synchronous adapter return, allowed after authority loss. Not a business success. */
    void returned(String token);
    /** Transport proved a definitive rejection, without a successful model response. */
    default void rejected(String token) { returned(token); }
    /** Local scope has exited: release proven unsent/returned envelopes, quarantine unknown dispatches. */
    void finished(String token);
    /** Recover only matching envelopes with durable proof; never turn a lease timeout into remote completion. */
    void recoverTracked(AuthorizedRun run, Invocation request);
}
