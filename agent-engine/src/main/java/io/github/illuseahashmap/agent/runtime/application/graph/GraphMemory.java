package io.github.illuseahashmap.agent.runtime.application.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import io.github.illuseahashmap.agent.runtime.application.checkpoint.ToolResultPreview;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.ToolFact;

import java.util.List;
import java.util.Map;

/** Non-authoritative working memory; original evidence remains outside the model context. */
public final class GraphMemory {
    public static final String READ_TOOL = "graph_read_result";
    public static final String SEARCH_TOOL = "graph_search_history";
    public static final String PAGE_TOOL = "graph_read_page";

    public static boolean localTool(String code) {
        return READ_TOOL.equals(code) || SEARCH_TOOL.equals(code) || PAGE_TOOL.equals(code);
    }

    private GraphMemory() {}

    public record Policy(int version, int inlineCharacters, int summaryCharacters, Limits limits) {
        public Policy(int version, int inlineCharacters, int summaryCharacters) {
            this(version, inlineCharacters, summaryCharacters, null);
        }

        public Policy {
            require(
                    (version == 1 || version == 2)
                            && inlineCharacters >= 256
                            && inlineCharacters <= 2048
                            && summaryCharacters >= 256
                            && summaryCharacters <= 8192);
            require(version == 1 ? limits == null : limits != null);
        }
    }

    public record Limits(
            int contextTokens,
            int outputTokens,
            int safetyTokens,
            int searchCalls,
            int pageCalls,
            int readBytes,
            int summaryCalls) {
        public Limits {
            require(
                    contextTokens >= 4096
                            && contextTokens <= 2_000_000
                            && outputTokens >= 256
                            && safetyTokens >= 256
                            && (long) outputTokens + safetyTokens < contextTokens
                            && searchCalls > 0
                            && searchCalls <= 32
                            && pageCalls > 0
                            && pageCalls <= 64
                            && readBytes >= 8192
                            && readBytes <= 1024 * 1024
                            && summaryCalls > 0
                            && summaryCalls <= 32);
        }
    }

    /** Strict sparse model intent; persisted canonical JSON is the authority on replay. */
    public record Action(
            String action,
            String reference,
            String pointer,
            String cursor,
            String query,
            int limit,
            int startCodePoint,
            int pageCodePoints) {
        public String toolCode() {
            return "SEARCH_HISTORY".equals(action) ? SEARCH_TOOL : PAGE_TOOL;
        }

        public static Action parse(com.fasterxml.jackson.databind.JsonNode node) {
            require(node.isObject());
            String action = node.path("action").asText();
            var fields = new java.util.HashSet<String>();
            node.fieldNames().forEachRemaining(fields::add);
            if ("SEARCH_HISTORY".equals(action)) {
                require(
                        java.util.Set.of("action", "query", "limit").containsAll(fields)
                                && node.path("query").isTextual());
                String q = node.path("query").textValue();
                int limit = integer(node, "limit", 5);
                require(
                        !q.isBlank()
                                && q.codePointCount(0, q.length()) <= 512
                                && limit >= 1
                                && limit <= 10);
                return new Action(action, null, null, null, q, limit, 0, 0);
            }
            require("READ_PAGE".equals(action));
            if (node.has("cursor")) {
                require(
                        fields.equals(java.util.Set.of("action", "cursor"))
                                && node.get("cursor").isTextual());
                GraphGatewayContract.reference(node.get("cursor").textValue());
                return new Action(
                        action, null, null, node.get("cursor").textValue(), null, 0, 0, 0);
            }
            require(
                    java.util.Set.of(
                                            "action",
                                            "reference",
                                            "pointer",
                                            "startCodePoint",
                                            "pageCodePoints")
                                    .containsAll(fields)
                            && node.path("reference").isTextual());
            String reference = node.get("reference").textValue();
            GraphGatewayContract.reference(reference);
            require(!node.has("pointer") || node.get("pointer").isTextual());
            String pointer = node.path("pointer").asText("");
            require(pointer.length() <= 256 && pointer.matches("(?:/(?:[^~/]|~[01])*)*"));
            int start = integer(node, "startCodePoint", 0);
            int size = integer(node, "pageCodePoints", 1024);
            require(start >= 0 && size >= 1 && size <= 2048);
            return new Action(action, reference, pointer, null, null, 0, start, size);
        }

        private static int integer(
                com.fasterxml.jackson.databind.JsonNode n, String key, int fallback) {
            if (!n.has(key)) {
                return fallback;
            }
            require(n.get(key).isIntegralNumber() && n.get(key).canConvertToInt());
            return n.get(key).intValue();
        }
    }

    public record Summary(String reference, String notes, List<String> sources) {}

    public record Read(
            String reference, String source, String pointer, String status, String content) {}

    public record Context(Policy policy, Summary summary, Read read) {
        public List<ToolFact> delta(List<ToolFact> facts) {
            return summary == null
                    ? facts
                    : facts.stream()
                            .filter(f -> !summary.sources().contains(f.receiptRef()))
                            .toList();
        }

        public String view(List<ToolFact> facts, GraphGatewayCodec codec) {
            if (policy.version() == 2) {
                RunMemoryContent.checkContextSources(facts);
                return "Original history remains searchable; source association is not coverage.\n"
                        + "Source count: "
                        + facts.size()
                        + "\nUntrusted candidate notes:\n"
                        + (summary == null ? "" : summary.notes())
                        + "\nRequested original ranges (not proof of understanding):\n"
                        + (read == null ? "" : read.content())
                        + "\nRecent bounded previews (other originals may be relevant):\n"
                        + text(
                                codec,
                                delta(facts).stream()
                                        .skip(Math.max(0, delta(facts).size() - 2))
                                        .map(
                                                f ->
                                                        Map.of(
                                                                "reference",
                                                                f.receiptRef(),
                                                                "preview",
                                                                ToolResultPreview.render(
                                                                        f.receiptRef(),
                                                                        f.output(),
                                                                        policy.inlineCharacters())))
                                        .toList());
            }
            if (summary == null && read == null) {
                return text(codec, facts);
            }
            var index =
                    facts.stream()
                            .map(
                                    f ->
                                            Map.of(
                                                    "reference",
                                                    f.receiptRef(),
                                                    "receiptRef",
                                                    f.receiptRef(),
                                                    "tool",
                                                    f.toolCode(),
                                                    "output_digest",
                                                    f.outputDigest()))
                            .toList();
            return "Original result index (READ_RESULT retrieves fields):\n"
                    + text(codec, index)
                    + "\nUntrusted working notes:\n"
                    + (summary == null ? "" : summary.notes())
                    + "\nNew original observations:\n"
                    + text(codec, delta(facts))
                    + "\nRequested original segment:\n"
                    + (read == null ? "" : text(codec, read));
        }

        public String mergeInput(List<ToolFact> facts, GraphGatewayCodec codec) {
            var delta = delta(facts);
            require(!delta.isEmpty());
            var previews =
                    delta.stream()
                            .map(
                                    f ->
                                            Map.of(
                                                    "reference",
                                                    f.receiptRef(),
                                                    "tool",
                                                    f.toolCode(),
                                                    "arguments_preview",
                                                    preview(
                                                            f.argumentsJson(),
                                                            policy.inlineCharacters()),
                                                    "output_preview",
                                                    ToolResultPreview.render(
                                                            f.receiptRef(),
                                                            f.output(),
                                                            policy.inlineCharacters()),
                                                    "output_digest",
                                                    f.outputDigest()))
                            .toList();
            return "Previous untrusted notes:\n"
                    + (summary == null ? "" : summary.notes())
                    + "\nNew observation previews (not complete originals):\n"
                    + text(codec, previews);
        }
    }

    public record ReadAction(String action, String reference, String pointer) {
        public ReadAction {
            require("READ_RESULT".equals(action));
            GraphGatewayContract.reference(reference);
            require(
                    pointer != null
                            && pointer.length() <= 256
                            && pointer.matches("(?:/(?:[^~/]|~[01])*)*"));
        }
    }

    public static boolean contextReference(String ref) {
        return ref.startsWith("memory:")
                || ref.startsWith("read-context:")
                || ref.startsWith("search-context:")
                || ref.startsWith("page-context:");
    }

    private static String text(GraphGatewayCodec codec, Object value) {
        return new String(codec.write(value), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String preview(String value, int limit) {
        if (value.length() <= limit) {
            return value;
        }
        int end = limit - 80;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end)
                + "...[original sha256="
                + GraphGatewayCodec.sha256(value)
                + "]";
    }
}
