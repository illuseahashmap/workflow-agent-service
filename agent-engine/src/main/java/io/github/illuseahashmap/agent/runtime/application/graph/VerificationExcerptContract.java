package io.github.illuseahashmap.agent.runtime.application.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Version 4: unique source keys with bounded, independently verified excerpts. */
public final class VerificationExcerptContract {
    public static final int MAX_EXCERPTS_PER_SOURCE = 4;
    public static final int MAX_EXCERPT_CHARACTERS = 2048;

    private VerificationExcerptContract() {}

    public record Verdict(String verdict, Map<String, List<String>> quotes, List<EvidenceVerification.Issue> issues) {}

    public static EvidenceVerification.ExplainedVerdict parse(JsonNode raw, GraphGatewayCodec codec) {
        require(raw.path("quotes").isObject());
        raw.path("quotes").elements().forEachRemaining(excerpts -> {
            require(excerpts.isArray() && !excerpts.isEmpty() && excerpts.size() <= MAX_EXCERPTS_PER_SOURCE);
            var seen = new HashSet<String>();
            for (var excerpt : excerpts) {
                require(excerpt.isTextual());
                String text = excerpt.textValue();
                require(!text.isBlank() && text.codePointCount(0, text.length()) <= MAX_EXCERPT_CHARACTERS
                        && seen.add(text));
            }
        });
        var parsed = codec.read(codec.write(raw), Verdict.class);
        return new EvidenceVerification.ExplainedVerdict(parsed.verdict(),
                parsed.quotes().entrySet().stream().flatMap(entry -> entry.getValue().stream()
                        .map(text -> new EvidenceVerification.Quote(entry.getKey(), text))).toList(), parsed.issues());
    }

    public static Map<String, Object> describe(Set<String> sources) {
        var properties = new TreeMap<String, Object>();
        sources.forEach(source -> properties.put(source, Map.of(
                "type", "array", "minItems", 1, "maxItems", MAX_EXCERPTS_PER_SOURCE, "uniqueItems", true,
                "items", Map.of("type", "string", "minLength", 1, "maxLength", MAX_EXCERPT_CHARACTERS))));
        return Map.of("supported_quotes_schema", Map.of("type", "object", "properties", properties,
                        "required", sources.stream().sorted().toList(), "additionalProperties", false),
                "rejected_quotes_schema", Map.of("type", "object", "maxProperties", 0),
                "source_count", sources.size(),
                "rule", "SUPPORTED: exactly these source keys, each once. Each value is an array of 1 to "
                        + MAX_EXCERPTS_PER_SOURCE + " distinct, nonblank, contiguous verbatim excerpts, each at most "
                        + MAX_EXCERPT_CHARACTERS + " Unicode code points. Never join separate passages into one excerpt. "
                        + "No duplicate keys, extra or missing sources. CONTRADICTED/INSUFFICIENT: quotes is {} "
                        + "and issues remains required. This format contract never prescribes the verdict.");
    }
}
