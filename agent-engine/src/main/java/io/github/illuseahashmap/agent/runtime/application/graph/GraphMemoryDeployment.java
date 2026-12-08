package io.github.illuseahashmap.agent.runtime.application.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;

/** Host-owned reviewed deployment manifest. Never read from tenant schemas or model responses. */
public final class GraphMemoryDeployment {
    private GraphMemoryDeployment() {}

    private static JsonNode manifest(String artifact) {
        String path =
                System.getProperty(
                        "workflow.graph.memory.manifest", System.getenv("GRAPH_MEMORY_MANIFEST"));
        require(path != null && !path.isBlank());
        try {
            var file = Path.of(path);
            require(Files.size(file) <= 65536);
            var value = new GraphGatewayCodec().read(Files.readAllBytes(file), JsonNode.class);
            require(
                    value.path("artifact_digest").asText().equals(artifact)
                            && value.path("memory_policy_version").asInt() == 2
                            && value.path("local_operations").isArray());
            var operations = new java.util.HashSet<String>();
            value.path("local_operations").forEach(n -> operations.add(n.asText()));
            require(
                    operations.containsAll(
                            java.util.Set.of(
                                    GraphMemory.READ_TOOL,
                                    GraphMemory.PAGE_TOOL,
                                    GraphMemory.SEARCH_TOOL)));
            return value;
        } catch (java.io.IOException failure) {
            throw new GraphGatewayException(GraphGatewayException.Code.AUTHORITY_DENIED);
        }
    }

    public static void requireArtifact(
            String artifact, GraphMemory.Policy policy, int modelCalls, int toolCalls) {
        if (policy.version() != 2) {
            return;
        }
        manifest(artifact);
        require(
                2L * modelCalls
                                + toolCalls
                                + 2L
                                        * (policy.limits().searchCalls()
                                                + policy.limits().pageCalls()
                                                + 2)
                                + 16
                        <= 512);
    }

    public static void requireModel(String artifact, String model, GraphMemory.Policy policy) {
        var limits = manifest(artifact).path("models").path(model);
        require(
                limits.path("context_tokens").asInt() == policy.limits().contextTokens()
                        && limits.path("output_tokens").asInt() == policy.limits().outputTokens()
                        && limits.path("verified_configuration").asBoolean(false));
    }

    public static void requirePublication(String model, GraphMemory.Policy policy) {
        if (policy.version() != 2) {
            return;
        }
        String path =
                System.getProperty(
                        "workflow.graph.memory.manifest", System.getenv("GRAPH_MEMORY_MANIFEST"));
        require(path != null && !path.isBlank());
        try {
            require(Files.size(Path.of(path)) <= 65536);
            var value =
                    new GraphGatewayCodec().read(Files.readAllBytes(Path.of(path)), JsonNode.class);
            requireModel(value.path("artifact_digest").asText(), model, policy);
        } catch (java.io.IOException invalid) {
            throw new GraphGatewayException(GraphGatewayException.Code.AUTHORITY_DENIED);
        }
    }
}
