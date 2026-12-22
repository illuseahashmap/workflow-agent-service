package io.github.illuseahashmap.agent.runtime.application.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Published configuration only; never inferred from a candidate or retrieved document. */
public record VerificationDecisionContract(Map<String, String> decisions, List<String> priority,
                                           List<Rule> rules, List<String> requestPointers) {
    public record Rule(String id, String description) {}

    public VerificationDecisionContract {
        require(decisions != null && !decisions.isEmpty() && decisions.size() <= 16);
        decisions.forEach((key, value) -> require(key != null && key.matches("[A-Z][A-Z0-9_]{0,63}")
                && value != null && !value.isBlank() && value.length() <= 1024));
        require(priority != null && priority.size() == decisions.size()
                && new HashSet<>(priority).equals(decisions.keySet()));
        require(rules != null && !rules.isEmpty() && rules.size() <= 16);
        var ids = new HashSet<String>();
        for (var rule : rules) {
            require(rule != null && rule.id() != null && rule.id().matches("[a-zA-Z0-9_.-]{1,64}")
                    && ids.add(rule.id()) && rule.description() != null
                    && !rule.description().isBlank() && rule.description().length() <= 2048);
        }
        require(requestPointers != null && requestPointers.size() <= 16
                && new HashSet<>(requestPointers).size() == requestPointers.size());
        requestPointers.forEach(p -> require(pointer(p)));
        decisions = java.util.Collections.unmodifiableMap(new TreeMap<>(decisions));
        priority = List.copyOf(priority);
        rules = List.copyOf(rules);
        requestPointers = List.copyOf(requestPointers);
    }

    public static VerificationDecisionContract parse(JsonNode schema, JsonNode node, GraphGatewayCodec codec) {
        require(node != null && node.isObject() && codec.write(node).length <= 16384);
        var contract = codec.read(codec.write(node), VerificationDecisionContract.class);
        var choices = schema.path("properties").path("decision").path("enum");
        require(choices.isArray());
        var names = new HashSet<String>();
        choices.forEach(choice -> {
            require(choice.isTextual());
            names.add(choice.asText());
        });
        require(names.equals(contract.decisions().keySet()));
        return contract;
    }

    public static boolean pointer(String value) {
        return value != null && value.length() <= 256 && value.startsWith("/")
                && value.matches("(?:/(?:[^~/]|~[01])*)+");
    }
}
