package io.github.illuseahashmap.agent.runtime.application.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Version 3 wire shape; unique sources are object keys, never repaired after generation. */
public final class VerificationQuoteContract {
    private VerificationQuoteContract() {}

    public record Verdict(String verdict, Map<String, String> quotes, List<EvidenceVerification.Issue> issues) {}

    public static EvidenceVerification.ExplainedVerdict parse(JsonNode raw, GraphGatewayCodec codec) {
        require(raw.path("quotes").isObject());
        raw.path("quotes").elements().forEachRemaining(value -> require(value.isTextual()));
        var parsed = codec.read(codec.write(raw), Verdict.class);
        return new EvidenceVerification.ExplainedVerdict(parsed.verdict(),
                parsed.quotes().entrySet().stream()
                        .map(e -> new EvidenceVerification.Quote(e.getKey(), e.getValue())).toList(), parsed.issues());
    }

    public static Map<String, Object> describe(Set<String> sources) {
        var properties = new TreeMap<String, Object>();
        sources.forEach(source -> properties.put(source, Map.of("type", "string", "minLength", 1)));
        var supportedQuotes = Map.of("type", "object", "properties", properties,
                "required", sources.stream().sorted().toList(), "additionalProperties", false);
        return Map.of("supported_quotes_schema", supportedQuotes,
                "rejected_quotes_schema", Map.of("type", "object", "maxProperties", 0),
                "source_count", sources.size(),
                "rule", "SUPPORTED: exactly these keys, each once, with one contiguous verbatim string. "
                        + "No arrays, duplicate keys, joined excerpts, extra or missing sources. "
                        + "CONTRADICTED/INSUFFICIENT: quotes is {} and issues remains required. "
                        + "This is a format contract, not evidence or a prescribed verdict.");
    }
}
