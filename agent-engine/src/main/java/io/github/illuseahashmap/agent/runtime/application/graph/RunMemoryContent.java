package io.github.illuseahashmap.agent.runtime.application.graph;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.ToolFact;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Deterministic, bounded projections of authorized originals. Coordinates always refer to
 * originals.
 */
public final class RunMemoryContent {
    public static final int MAX_SOURCE_BYTES = 8 * 1024 * 1024;
    public static final int CHUNK = 1024;
    public static final int STRIDE = 896;
    private static final JsonMapper JSON =
            JsonMapper.builder(
                            JsonFactory.builder()
                                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                    .streamReadConstraints(
                                            StreamReadConstraints.builder()
                                                    .maxNestingDepth(20)
                                                    .maxStringLength(MAX_SOURCE_BYTES)
                                                    .maxNumberLength(128)
                                                    .build())
                                    .build())
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .build();
    private static final Pattern WORD =
            Pattern.compile("[\\p{IsHan}]+|[\\p{IsLatin}\\p{N}]+(?:[-_.][\\p{IsLatin}\\p{N}]+)*");

    private RunMemoryContent() {}

    public record Field(String source, String digest, String pointer, String text) {}

    public record Range(
            String source,
            String digest,
            String pointer,
            int start,
            int end,
            String content,
            List<Integer> hits) {}

    public record Search(
            String status,
            List<Range> ranges,
            int matches,
            int omitted,
            boolean termsTruncated,
            String snapshotDigest) {}

    public record Page(
            String status,
            String source,
            String sourceDigest,
            String pointer,
            int start,
            int end,
            int sourceLength,
            String content,
            boolean hasMore,
            String segmentDigest,
            int canonicalizationVersion) {}

    private record Hit(Field field, int chunkStart, int start, int end, int score, int ordinal) {}

    public static String snapshot(List<ToolFact> facts) {
        return GraphGatewayCodec.sha256(
                facts.stream()
                        .map(f -> f.receiptRef() + ":" + f.outputDigest())
                        .reduce("", (a, b) -> a + "\n" + b));
    }

    public static void checkSources(List<ToolFact> facts) {
        long bytes = 0;
        for (var fact : facts) {
            io.github.illuseahashmap.workflow.shared.context.ExecutionDeadline.remainingOrNull();
            bytes += fact.output().getBytes(StandardCharsets.UTF_8).length;
            if (bytes > MAX_SOURCE_BYTES) {
                throw new IllegalArgumentException("INDEX_LIMIT_EXCEEDED");
            }
            if (!GraphGatewayCodec.sha256(fact.output()).equals(fact.outputDigest())) {
                throw new IllegalArgumentException("SOURCE_DIGEST_MISMATCH");
            }
        }
    }

    /** A model-context limit must enter the durable stop path, not become a retryable HTTP 500. */
    public static void checkContextSources(List<ToolFact> facts) {
        try {
            checkSources(facts);
        } catch (IllegalArgumentException failure) {
            if ("INDEX_LIMIT_EXCEEDED".equals(failure.getMessage())) {
                throw new GraphGatewayException(GraphGatewayException.Code.CONTEXT_DENIED);
            }
            throw failure;
        }
    }

    public static Field field(ToolFact fact, String pointer) {
        if (fact.output().getBytes(StandardCharsets.UTF_8).length > MAX_SOURCE_BYTES) {
            throw new IllegalArgumentException("INDEX_LIMIT_EXCEEDED");
        }
        JsonNode root;
        try {
            root = JSON.readTree(fact.output());
        } catch (Exception invalid) {
            // JSON-looking malformed originals must not silently lose duplicate-key/precision
            // checks.
            String stripped = fact.output().stripLeading();
            if (!pointer.isEmpty() || stripped.startsWith("{") || stripped.startsWith("[")) {
                throw new IllegalArgumentException("NOT_JSON");
            }
            return new Field(fact.receiptRef(), fact.outputDigest(), pointer, fact.output());
        }
        if (root == null) {
            return new Field(fact.receiptRef(), fact.outputDigest(), pointer, "");
        }
        JsonNode node = root.at(pointer);
        if (node.isMissingNode()) {
            throw new IllegalArgumentException("MISSING_FIELD");
        }
        return new Field(
                fact.receiptRef(),
                fact.outputDigest(),
                pointer,
                node.isTextual() ? node.textValue() : canonical(node));
    }

    private static String canonical(JsonNode node) {
        if (node.isObject()) {
            var sorted = JSON.createObjectNode();
            var names = new TreeSet<String>();
            node.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                try {
                    sorted.set(name, JSON.readTree(canonical(node.get(name))));
                } catch (Exception impossible) {
                    throw new IllegalArgumentException("NOT_JSON", impossible);
                }
            }
            return sorted.toString();
        }
        if (node.isArray()) {
            var items = new ArrayList<String>();
            node.forEach(item -> items.add(canonical(item)));
            return "[" + String.join(",", items) + "]";
        }
        return node.toString();
    }

    public static Page page(ToolFact fact, String pointer, int start, int size) {
        if (size < 1 || size > 2048) {
            throw new IllegalArgumentException("INVALID_PAGE_SIZE");
        }
        Field field = field(fact, pointer);
        int length = field.text().codePointCount(0, field.text().length());
        if (start < 0 || start > length) {
            throw new IllegalArgumentException("INVALID_OFFSET");
        }
        int end = Math.min(length, start + size);
        // Leave room for the full immutable envelope and cursor; JSON escaping is measured below.
        String content = slice(field.text(), start, end);
        while (end > start && jsonBytes(content) > 6000) {
            content = slice(field.text(), start, --end);
        }
        if (end == start && start < length) {
            throw new IllegalArgumentException("CONTEXT_DENIED");
        }
        return new Page(
                length == 0 ? "EMPTY" : "OK",
                field.source(),
                field.digest(),
                pointer,
                start,
                end,
                length,
                content,
                end < length,
                GraphGatewayCodec.sha256(content),
                1);
    }

    public static Search search(
            List<ToolFact> facts, String query, int limit, int byteBudget, int neighbors) {
        return searchProjected(
                project(facts), snapshot(facts), query, limit, byteBudget, neighbors);
    }

    public static List<Field> project(List<ToolFact> facts) {
        checkSources(facts);
        var fields = new ArrayList<Field>();
        for (var fact : facts) {
            io.github.illuseahashmap.workflow.shared.context.ExecutionDeadline.remainingOrNull();
            try {
                JsonNode root = JSON.readTree(fact.output());
                if (root != null) {
                    flatten(fact, root, "", fields);
                }
            } catch (java.io.IOException invalid) {
                String stripped = fact.output().stripLeading();
                if (stripped.startsWith("{") || stripped.startsWith("[")) {
                    throw new IllegalArgumentException("NOT_JSON");
                }
                fields.add(new Field(fact.receiptRef(), fact.outputDigest(), "", fact.output()));
            }
        }
        return List.copyOf(fields);
    }

    public static String encodeProjection(List<Field> fields) {
        try {
            return JSON.writeValueAsString(fields);
        } catch (java.io.IOException invalid) {
            throw new IllegalArgumentException("INDEX_FAILED", invalid);
        }
    }

    public static List<Field> decodeProjection(String body) {
        if (body.getBytes(StandardCharsets.UTF_8).length > 16 * 1024 * 1024) {
            throw new IllegalArgumentException("INDEX_LIMIT_EXCEEDED");
        }
        try {
            return List.of(JSON.readValue(body, Field[].class));
        } catch (java.io.IOException invalid) {
            throw new IllegalArgumentException("INDEX_FAILED", invalid);
        }
    }

    public static Search searchProjected(
            List<Field> fields,
            String snapshot,
            String query,
            int limit,
            int byteBudget,
            int neighbors) {
        if (query == null
                || query.isBlank()
                || query.codePointCount(0, query.length()) > 512
                || limit < 1
                || limit > 10
                || byteBudget < 256
                || neighbors < 0
                || neighbors > 1) {
            throw new IllegalArgumentException("INVALID_SEARCH");
        }
        var allTerms = terms(query);
        var queryTerms = allTerms.stream().limit(128).toList();
        var hits = new ArrayList<Hit>();
        int chunks = 0;
        for (var field : fields) {
            int length = field.text().codePointCount(0, field.text().length());
            for (int start = 0; start < length; start += STRIDE) {
                io.github.illuseahashmap.workflow.shared.context.ExecutionDeadline
                        .remainingOrNull();
                if (++chunks > 4096) {
                    throw new IllegalArgumentException("INDEX_LIMIT_EXCEEDED");
                }
                int end = Math.min(length, start + CHUNK);
                String chunkText =
                        Normalizer.normalize(slice(field.text(), start, end), Normalizer.Form.NFC)
                                .toLowerCase(Locale.ROOT);
                var words = terms(chunkText);
                int score =
                        queryTerms.stream()
                                .filter(
                                        t ->
                                                words.contains(t)
                                                        || (t.codePointCount(0, t.length()) == 1
                                                                && Character.UnicodeScript.of(
                                                                                t.codePointAt(0))
                                                                        == Character.UnicodeScript
                                                                                .HAN
                                                                && chunkText.contains(t)))
                                .mapToInt(t -> t.matches(".*[-_.].*") ? 6 : 2)
                                .sum();
                if (score > 0) {
                    hits.add(
                            new Hit(
                                    field,
                                    start,
                                    Math.max(0, start - neighbors * STRIDE),
                                    Math.min(length, end + neighbors * STRIDE),
                                    score,
                                    chunks));
                }
                if (end == length) {
                    break;
                }
            }
        }
        hits.sort(Comparator.comparingInt(Hit::score).reversed().thenComparingInt(Hit::ordinal));
        // First pass protects source diversity; second fills remaining slots deterministically.
        var ranked = new ArrayList<Hit>();
        var counts = new HashMap<String, Integer>();
        for (var h : hits) {
            if (counts.merge(h.field().source(), 1, Integer::sum) <= 2) {
                ranked.add(h);
            }
        }
        for (var h : hits) {
            if (!ranked.contains(h)) {
                ranked.add(h);
            }
        }
        var selected = new ArrayList<Hit>();
        int candidates = Math.min(limit, ranked.size());
        for (var h : ranked.subList(0, candidates)) {
            var trial = new ArrayList<>(selected);
            trial.add(h);
            if (jsonBytes(merge(trial)) <= byteBudget) {
                selected.add(h);
            }
        }
        var ranges = merge(selected);
        return new Search(
                hits.isEmpty() ? "NO_MATCH" : ranges.isEmpty() ? "CONTEXT_DENIED" : "OK",
                ranges,
                hits.size(),
                hits.size() - selected.size(),
                allTerms.size() > 128,
                snapshot);
    }

    private static void flatten(ToolFact fact, JsonNode node, String pointer, List<Field> target) {
        if (target.size() >= 4096) {
            throw new IllegalArgumentException("INDEX_LIMIT_EXCEEDED");
        }
        if (node.isObject()) {
            var names = new TreeSet<String>();
            node.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                flatten(
                        fact,
                        node.get(name),
                        pointer + "/" + name.replace("~", "~0").replace("/", "~1"),
                        target);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                flatten(fact, node.get(i), pointer + "/" + i, target);
            }
        } else {
            target.add(
                    new Field(
                            fact.receiptRef(),
                            fact.outputDigest(),
                            pointer,
                            node.isTextual() ? node.textValue() : canonical(node)));
        }
    }

    private static List<Range> merge(List<Hit> hits) {
        var result = new ArrayList<Range>();
        for (var hit : hits) {
            int start = hit.start();
            int end = hit.end();
            var ids = new ArrayList<Integer>();
            ids.add(hit.ordinal());
            boolean changed;
            do {
                changed = false;
                for (int i = 0; i < result.size(); i++) {
                    var r = result.get(i);
                    if (r.source().equals(hit.field().source())
                            && r.digest().equals(hit.field().digest())
                            && r.pointer().equals(hit.field().pointer())
                            && r.start() <= end
                            && r.end() >= start) {
                        start = Math.min(start, r.start());
                        end = Math.max(end, r.end());
                        ids.addAll(r.hits());
                        result.remove(i);
                        changed = true;
                        break;
                    }
                }
            } while (changed);
            ids.sort(Integer::compareTo);
            result.add(
                    new Range(
                            hit.field().source(),
                            hit.field().digest(),
                            hit.field().pointer(),
                            start,
                            end,
                            slice(hit.field().text(), start, end),
                            List.copyOf(ids)));
        }
        return List.copyOf(result);
    }

    static Set<String> terms(String text) {
        String normalized =
                Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        var terms = new LinkedHashSet<String>();
        var matcher = WORD.matcher(normalized);
        while (matcher.find()) {
            String word = matcher.group();
            int[] points = word.codePoints().toArray();
            if (Character.UnicodeScript.of(points[0]) == Character.UnicodeScript.HAN) {
                if (points.length == 1) {
                    terms.add(word);
                }
                for (int i = 0; i < points.length - 1; i++) {
                    terms.add(new String(points, i, 2));
                }
            } else {
                terms.add(word);
                terms.addAll(Arrays.asList(word.split("[-_.]")));
            }
        }
        return terms;
    }

    private static int jsonBytes(Object value) {
        try {
            return JSON.writeValueAsBytes(value).length;
        } catch (Exception failure) {
            throw new IllegalArgumentException("SERIALIZATION_FAILED", failure);
        }
    }

    public static String slice(String text, int start, int end) {
        return text.substring(text.offsetByCodePoints(0, start), text.offsetByCodePoints(0, end));
    }
}
