package io.github.illuseahashmap.agent.runtime.application.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;

import java.nio.charset.StandardCharsets;

/** One structural repair; neither tool selection nor business values may change. */
public final class GraphToolArgumentRepair {
    public static final String PREFIX = "tool:repair:";

    private GraphToolArgumentRepair() {}

    /** Explicit published-version opt-in; absent or malformed flags stay disabled. */
    public static boolean enabled(GraphGatewayCodec codec, String schema) {
        if (schema == null || schema.isBlank()) {
            return false;
        }
        var flag =
                codec.read(schema.getBytes(StandardCharsets.UTF_8), JsonNode.class)
                        .get("x-graph-tool-argument-repair");
        return flag != null
                && flag.isObject()
                && flag.size() == 1
                && flag.path("version").isIntegralNumber()
                && "1".equals(flag.path("version").asText());
    }

    public record Context(ModelProviderResponse original) {}

    public static JsonNode envelope(ModelProviderResponse response) {
        var codec = new GraphGatewayCodec();
        JsonNode value;
        if (response.toolCall() != null) {
            var node = new ObjectMapper().createObjectNode();
            require(response.toolCall().argumentsJson() != null);
            node.put("action", "TOOL_CALL");
            node.put("tool", response.toolCall().name());
            node.set("arguments", codec.read(response.toolCall().argumentsJson()
                    .getBytes(StandardCharsets.UTF_8), JsonNode.class));
            value = node;
        } else {
            require(response.content() != null);
            value = codec.read(response.content().getBytes(StandardCharsets.UTF_8), JsonNode.class);
        }
        require(value.isObject());
        if ("TOOL_CALL".equals(value.path("action").asText())) {
            requireCall(value);
        } else {
            require("TOOL_CALLS".equals(value.path("action").asText())
                    && value.path("tools").isArray() && !value.path("tools").isEmpty()
                    && value.path("tools").size() <= 16);
            value.path("tools").forEach(GraphToolArgumentRepair::requireCall);
        }
        return value;
    }

    private static void requireCall(JsonNode value) {
        require(value.isObject() && value.path("tool").isTextual()
                && !value.path("tool").asText().isBlank() && value.path("arguments").isObject());
    }

    public static void requirePreserved(Context context, ModelProviderResponse response) {
        JsonNode original = envelope(context.original());
        JsonNode repaired = envelope(response);
        require(original.path("action").equals(repaired.path("action")));
        if ("TOOL_CALL".equals(original.path("action").asText())) {
            compareCall(original, repaired);
        } else {
            require(original.path("tools").size() == repaired.path("tools").size());
            for (int i = 0; i < original.path("tools").size(); i++) {
                compareCall(original.path("tools").get(i), repaired.path("tools").get(i));
            }
            var left = (ObjectNode) original.deepCopy();
            var right = (ObjectNode) repaired.deepCopy();
            left.remove("tools");
            right.remove("tools");
            require(left.equals(right));
        }
    }

    private static void compareCall(JsonNode original, JsonNode repaired) {
        require(sameValues(original.path("arguments"), repaired.path("arguments")));
        var left = (ObjectNode) original.deepCopy();
        var right = (ObjectNode) repaired.deepCopy();
        left.remove("arguments");
        right.remove("arguments");
        require(left.equals(right));
    }

    private static boolean sameValues(JsonNode left, JsonNode right) {
        while (left.isArray() && left.size() == 1) {
            left = left.get(0);
        }
        while (right.isArray() && right.size() == 1) {
            right = right.get(0);
        }
        if (left.isObject() && right.isObject()) {
            if (left.size() != right.size()) {
                return false;
            }
            for (var field : left.properties()) {
                if (!right.has(field.getKey()) || !sameValues(field.getValue(), right.get(field.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        if (left.isArray() && right.isArray() && left.size() == right.size()) {
            for (int i = 0; i < left.size(); i++) {
                if (!sameValues(left.get(i), right.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return left.equals(right);
    }
}
