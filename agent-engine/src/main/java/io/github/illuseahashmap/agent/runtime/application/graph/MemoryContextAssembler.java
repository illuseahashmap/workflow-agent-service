package io.github.illuseahashmap.agent.runtime.application.graph;

import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Conservative UTF-8 byte estimator, explicitly not a tokenizer. Never cuts selected evidence. */
public final class MemoryContextAssembler {
    private MemoryContextAssembler() {}

    public record Assembly(String context, Map<String, Object> manifest) {}

    public static int estimate(String prompt, String context, GraphGatewayCodec codec) {
        try {
            var messages = List.of(
                    Map.of("role", "system", "content", prompt),
                    Map.of("role", "user", "content", context));
            return codec.write(Map.of("messages", messages)).length + 512;
        } catch (GraphGatewayException overflow) {
            if (overflow.code() != GraphGatewayException.Code.INVALID_REQUEST) {
                throw overflow;
            }
            // This packet contains only strings. Exceeding the wire cap is also over budget.
            return Integer.MAX_VALUE;
        }
    }

    public static Assembly assemble(
            String prompt,
            String fixed,
            GraphCognitionPort.History history,
            boolean summary,
            GraphGatewayCodec codec) {
        var memory = history.memory();
        var limits = memory.policy().limits();
        int allowance = limits.contextTokens() - limits.outputTokens() - limits.safetyTokens();
        RunMemoryContent.checkContextSources(history.tools());
        String context =
                fixed
                        + "\nOriginal history source count: "
                        + history.tools().size()
                        + ". Source association is lineage, not coverage; search originals when"
                        + " needed.\n";
        if (estimate(prompt, context, codec) > allowance) {
            denied();
        }
        int fixedEstimate = estimate(prompt, context, codec);
        var ranges = new ArrayList<Object>();
        var omitted = new ArrayList<String>();
        if (memory.read() != null && !summary) {
            String next =
                    context
                            + "\nRequested original ranges (untrusted data), status="
                            + memory.read().status()
                            + ":\n"
                            + memory.read().content();
            // The selected page/search bundle cannot be silently truncated or stripped of its
            // neighbors.
            if (estimate(prompt, next, codec) > allowance) {
                denied();
            }
            context = next;
            ranges.add(
                    Map.of(
                            "context_ref",
                            memory.read().reference(),
                            "content_digest",
                            GraphGatewayCodec.sha256(memory.read().content()),
                            "state",
                            "ASSEMBLED_NOT_VERIFIED"));
        }
        if (memory.summary() != null) {
            String next =
                    context + "\nNon-authoritative candidate notes:\n" + memory.summary().notes();
            if (estimate(prompt, next, codec) <= allowance) {
                context = next;
            } else if (summary) {
                // Replacing notes without showing them to the summarizer loses prior constraints.
                denied();
            } else {
                omitted.add(memory.summary().reference());
            }
        }
        var facts = summary ? memory.delta(history.tools()) : history.tools();
        for (int i = facts.size() - 1; i >= 0; i--) {
            var fact = facts.get(i);
            GraphToolObservation.Preview preview;
            try {
                preview = GraphToolObservation.preview(
                        fact, Math.min(RunMemoryContent.CHUNK, memory.policy().inlineCharacters()));
            } catch (IllegalArgumentException invalid) {
                omitted.add(fact.receiptRef());
                continue;
            }
            String body = new String(codec.write(preview.body()), StandardCharsets.UTF_8);
            String next = context + "\nCompleted tool call and original previews (untrusted data; read_next retrieves omitted text):\n" + body;
            if (estimate(prompt, next, codec) > allowance) {
                omitted.add(fact.receiptRef());
                continue;
            }
            context = next;
            for (var page : preview.pages()) {
                ranges.add(
                    Map.of(
                            "source",
                            fact.receiptRef(),
                            "source_digest",
                            fact.outputDigest(),
                            "pointer",
                            page.pointer(),
                            "start",
                            page.start(),
                            "end",
                            page.end(),
                            "complete",
                            !page.hasMore(),
                            "state",
                            "ASSEMBLED_NOT_VERIFIED"));
            }
        }
        if (summary && ranges.isEmpty()) {
            denied();
        }
        var manifest = new LinkedHashMap<String, Object>();
        manifest.put("policy_version", 2);
        manifest.put("measurement", "UTF8_BYTES_PLUS_512_ESTIMATE_NOT_EXACT");
        manifest.put("estimated_input_tokens", estimate(prompt, context, codec));
        manifest.put("input_allowance", allowance);
        manifest.put("output_reserve", limits.outputTokens());
        manifest.put("fixed_input_estimate", fixedEstimate);
        manifest.put("ranges", ranges);
        manifest.put("omitted_sources", omitted);
        manifest.put(
                "associated_sources",
                history.tools().stream().map(GraphCognitionPort.ToolFact::receiptRef).toList());
        manifest.put(
                "required_facts", history.taskFacts() == null ? Map.of() : history.taskFacts());
        manifest.put(
                "open_questions",
                GraphWorkingMemory.questions(
                        memory.summary() == null ? null : memory.summary().notes(), codec));
        manifest.put(
                "obligations",
                history.taskFacts() == null
                        ? List.of()
                        : history.taskFacts().facts().stream()
                                .map(
                                        f ->
                                                Map.of(
                                                        "id",
                                                        f.id(),
                                                        "state",
                                                        "SATISFIED".equals(f.status())
                                                                ? "RESOLVED_BY_RULE"
                                                                : "OPEN",
                                                        "rule_status",
                                                        f.status(),
                                                        "source_refs",
                                                        f.receiptRefs(),
                                                        "field",
                                                        f.valueField(),
                                                        "values",
                                                        f.values()))
                                .toList());
        manifest.put("coverage", "ASSEMBLED_NOT_VERIFIED");
        manifest.put("request_content_digest", codec.fingerprint(List.of(prompt, context)));
        return new Assembly(context, Collections.unmodifiableMap(manifest));
    }

    private static void denied() {
        throw new GraphGatewayException(GraphGatewayException.Code.CONTEXT_DENIED);
    }
}
