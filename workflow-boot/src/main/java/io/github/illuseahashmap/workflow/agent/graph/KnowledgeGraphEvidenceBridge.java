package io.github.illuseahashmap.workflow.agent.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphMemory;
import io.github.illuseahashmap.agent.runtime.application.graph.RunMemoryContent;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.ToolFact;
import io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailure;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailureCategory;
import io.github.illuseahashmap.agent.runtime.domain.ResultStatus;
import io.github.illuseahashmap.knowledge.retrieval.application.port.RunEvidenceStorePort;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * The graph owns paging admission; knowledge owns immutable originals and current authorization.
 */
@Component
public final class KnowledgeGraphEvidenceBridge implements GraphExternalEvidencePort {
    private static final String PREFIX = "/_continuation/";
    private final ObjectProvider<RunEvidenceStorePort> stores;
    private final ObjectMapper json;

    public KnowledgeGraphEvidenceBridge(
            ObjectProvider<RunEvidenceStorePort> stores, ObjectMapper json) {
        this.stores = stores;
        this.json = json;
    }

    @Override
    public boolean supports(ToolFact source, String pointer) {
        return "knowledge_search".equals(source.toolCode())
                && pointer != null
                && pointer.startsWith(PREFIX);
    }

    private ObjectNode result(ToolFact source) {
        try {
            return (ObjectNode) json.readTree(source.output());
        } catch (java.io.IOException | ClassCastException invalid) {
            throw denied();
        }
    }

    private RunEvidenceStorePort store() {
        var store = stores.getIfAvailable();
        if (store == null) {
            throw denied();
        }
        return store;
    }

    private RunEvidenceStorePort.Access access(AuthorizedRun run) {
        return new RunEvidenceStorePort.Access(
                run.binding().tenantCode(),
                run.binding().runId(),
                run.binding().agentVersionId(),
                run.principalId());
    }

    private String[] target(ToolFact source, String pointer) {
        if (!supports(source, pointer)) {
            throw denied();
        }
        var pieces = pointer.substring(PREFIX.length()).split("/", -1);
        if (pieces.length != 2
                || !pieces[0].equals(
                        result(source).path("continuation").path("snapshotRef").asText())
                || !pieces[1].matches("directory|[0-9]{1,4}")) {
            throw denied();
        }
        return pieces;
    }

    @Override
    public RunMemoryContent.Page read(
            AuthorizedRun run, ToolFact source, GraphMemory.Action action) {
        var target = target(source, action.pointer());
        String original = authorized(() -> store().text(access(run), target[0], target[1]));
        // Reuse Unicode/escaping bounds; restore the immutable receipt digest for graph cursor
        // binding.
        var virtual =
                new ToolFact(
                        source.receiptRef(),
                        source.toolCode(),
                        source.argumentsJson(),
                        encode(Map.of("text", original)),
                        source.outputDigest());
        var page =
                RunMemoryContent.page(
                        virtual, "/text", action.startCodePoint(), action.pageCodePoints());
        return new RunMemoryContent.Page(
                page.status(),
                source.receiptRef(),
                source.outputDigest(),
                action.pointer(),
                page.start(),
                page.end(),
                page.sourceLength(),
                page.content(),
                page.hasMore(),
                page.segmentDigest(),
                1);
    }

    @Override
    public void delivered(
            AuthorizedRun run, ToolFact source, String operationId, RunMemoryContent.Page page) {
        var target = target(source, page.pointer());
        if (!"directory".equals(target[1]) && page.end() > page.start()) {
            authorized(
                    () -> {
                        store().recordDelivered(
                                        access(run),
                                        target[0],
                                        target[1],
                                        page.start(),
                                        page.end(),
                                        operationId);
                        return true;
                    });
        }
    }

    @Override
    public Map<String, Object> navigation(ToolFact source) {
        if (!"knowledge_search".equals(source.toolCode())) {
            return Map.of();
        }
        var continuation = result(source).path("continuation");
        if (!continuation.isObject()) {
            return Map.of();
        }
        String snapshot = continuation.path("snapshotRef").asText();
        if (!snapshot.matches("knowledge-snapshot:[A-Za-z0-9-]{1,64}")) {
            throw denied();
        }
        return Map.of(
                "source",
                source.receiptRef(),
                "action",
                "READ_PAGE",
                "pointer",
                PREFIX + snapshot + "/directory",
                "reason",
                "OMITTED_ADJACENT_EVIDENCE",
                "requiredIncomplete",
                continuation.path("requiredIncomplete").asBoolean(),
                "deliveryIsNotVerification",
                true);
    }

    @Override
    public ToolFact verificationFact(AuthorizedRun run, ToolFact source, boolean finalValidation) {
        if (!"knowledge_search".equals(source.toolCode())) {
            return source;
        }
        var body = result(source);
        if (!body.hasNonNull("continuation")) {
            return source;
        }
        String snapshot = body.path("continuation").path("snapshotRef").asText();
        var port = store();
        var coverage = authorized(() -> port.coverage(access(run), snapshot));
        if (finalValidation && !coverage.requiredCovered()) {
            throw new AgentExecutionException(
                    new AgentFailure(
                            "AGENT_DECISION_UNVERIFIED",
                            AgentFailureCategory.RESULT_POLICY,
                            false,
                            ResultStatus.PARTIAL,
                            "Required adjacent evidence has not been completely delivered"));
        }
        var references = coverage.references();
        body.put("status", "SUCCESS");
        body.set(
                "evidence",
                json.valueToTree(
                        references.stream().map(ref -> Map.of("reference", ref)).toList()));
        body.set(
                "citations",
                json.valueToTree(
                        references.stream()
                                .map(ref -> Map.of("reference", ref, "citationId", ref.locator()))
                                .toList()));
        // Only metadata from actually covered groups participates in citation checking. No full raw
        // text is injected.
        String projection = encode(body);
        return new ToolFact(
                source.receiptRef(),
                source.toolCode(),
                source.argumentsJson(),
                projection,
                GraphGatewayCodec.sha256(projection));
    }

    private static <T> T authorized(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (IllegalStateException | IllegalArgumentException unavailable) {
            throw denied();
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw denied();
        }
    }

    private static AgentExecutionException denied() {
        return new AgentExecutionException(
                new AgentFailure(
                        "KNOWLEDGE_RESULT_ACCESS_REVOKED",
                        AgentFailureCategory.RESULT_POLICY,
                        false,
                        ResultStatus.REJECTED,
                        "Knowledge evidence is unavailable"));
    }
}
