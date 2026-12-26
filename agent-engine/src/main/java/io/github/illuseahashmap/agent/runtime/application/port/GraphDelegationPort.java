package io.github.illuseahashmap.agent.runtime.application.port;

import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;

/** A child is a separately leased Run. Waiting is not a successful tool execution. */
public interface GraphDelegationPort {
    record Outcome(long childRunId, String expert, String status, String content) {}

    Outcome delegate(AuthorizedRun parent, Invocation request, String expert);

    AgentTool.ResultAccessContext childContext(
            AgentTool.ResultAccessContext parent, long childRunId, String operation, String expert,
            String status, String content);
}
