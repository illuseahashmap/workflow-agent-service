package io.github.illuseahashmap.workflow.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.port.AgentTool;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailure;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailureCategory;
import io.github.illuseahashmap.agent.runtime.domain.ResultStatus;
import io.github.illuseahashmap.knowledge.ingestion.application.port.EmbeddingModelException;
import io.github.illuseahashmap.knowledge.retrieval.application.port.KnowledgeRetrievalUseCase;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalRequest;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalResult;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** Read-only governed knowledge tool. It never bypasses the retrieval application port. */
@Component
public final class KnowledgeSearchAgentTool implements AgentTool {
    private static final String INPUT_SCHEMA =
            """
            {"type":"object","required":["query"],"properties":{
            "query":{"type":"string","minLength":1,"maxLength":2000,
            "description":"Main search question with original factual constraints. Never append instructions, explanations or hypothetical conditions."},
            "auxiliaryQueries":{"type":"array","maxItems":1,"items":{"type":"string","minLength":1,"maxLength":2000},
            "description":"Topic keywords only: no numbers, ranges, comparisons, negations or eligibility rules. Keep all facts in query; omit auxiliary if unsure."},
            "knowledgeScopes":{"type":"array","items":{"type":"string"}},
            "maxResults":{"type":"integer","minimum":1,"maximum":20}}}
            """;

    private final ObjectProvider<KnowledgeRetrievalUseCase> useCaseProvider;
    private final ObjectMapper objectMapper;
    private final io.github.illuseahashmap.knowledge.retrieval.application.port.RunEvidenceStorePort
            evidenceStore;

    public KnowledgeSearchAgentTool(
            ObjectProvider<KnowledgeRetrievalUseCase> useCaseProvider, ObjectMapper objectMapper) {
        this(useCaseProvider, objectMapper, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public KnowledgeSearchAgentTool(
            ObjectProvider<KnowledgeRetrievalUseCase> useCaseProvider,
            ObjectMapper objectMapper,
            ObjectProvider<
                            io.github.illuseahashmap.knowledge.retrieval.application.port
                                    .RunEvidenceStorePort>
                    stores) {
        this.evidenceStore = stores == null ? null : stores.getIfAvailable();
        this.useCaseProvider = useCaseProvider;
        this.objectMapper = objectMapper;
    }

    @Override
    public String name() {
        return "knowledge_search";
    }

    @Override
    public String inputSchema() {
        return INPUT_SCHEMA;
    }

    @Override
    public void validateResultAccess(ResultAccessContext context, String output) {
        validateAccess(context, output, null);
    }

    @Override
    public void validateDelegatedResultAccess(ResultAccessContext child, long parentRunId, String output) {
        validateAccess(child, output, parentRunId);
    }

    private void validateAccess(ResultAccessContext context, String output, Long parentRunId) {
        try {
            if (context.agentVersionId() == null) {
                throw new IllegalStateException("Published AgentVersion is required");
            }
            var result = objectMapper.readTree(output);
            if (result.hasNonNull("continuation")) {
                if (evidenceStore == null || context.runId() <= 0) {
                    throw new IllegalStateException("Run evidence unavailable");
                }
                var access =
                        new io.github.illuseahashmap.knowledge.retrieval.application.port
                                .RunEvidenceStorePort.Access(
                                context.tenantCode(),
                                context.runId(),
                                context.agentVersionId(),
                                context.principalId());
                var ref = result.path("continuation").path("snapshotRef").asText();
                if (parentRunId == null) {
                    evidenceStore.validate(access, ref);
                } else {
                    evidenceStore.validateDelegated(access, parentRunId, ref);
                }
                // The frozen snapshot is authoritative for continuation results, including omitted
                // sources.
                // Legacy trace validation requires SUCCESS and exact delivered references, so
                // cannot authorize a partial directory.
                return;
            }
            var references =
                    new java.util.ArrayList<
                            io.github.illuseahashmap.knowledge.retrieval.domain
                                    .EvidenceReference>();
            for (var evidence : result.path("evidence")) {
                references.add(
                        objectMapper.treeToValue(
                                evidence.path("reference"),
                                io.github.illuseahashmap.knowledge.retrieval.domain
                                        .EvidenceReference.class));
            }
            java.util.Objects.requireNonNull(useCaseProvider.getIfAvailable())
                    .validateResultAccess(
                            context.tenantCode(),
                            context.agentVersionId(),
                            context.principalId(),
                            result.path("traceId").asText(),
                            references);
        } catch (RuntimeException | JsonProcessingException failure) {
            throw new AgentExecutionException(
                    new AgentFailure(
                            "KNOWLEDGE_RESULT_ACCESS_REVOKED",
                            AgentFailureCategory.RESULT_POLICY,
                            false,
                            ResultStatus.REJECTED,
                            "历史知识证据已失效或无权访问，请重新发起经过授权的运行"),
                    failure);
        }
    }

    private static List<String> auxiliaryQueries(Map<String, Object> args) {
        if (!(args.get("auxiliaryQueries") instanceof List<?> queries)
                || queries.size() != 1
                || !(queries.getFirst() instanceof String query)
                || query.isBlank()
                || query.length() > 2000) {
            return List.of();
        }
        return List.of(query.trim());
    }

    @Override
    public Result execute(Request request) {
        KnowledgeRetrievalUseCase useCase = useCaseProvider.getIfAvailable();
        if (useCase == null) {
            throw new IllegalStateException("Knowledge retrieval is not configured");
        }
        Map<String, Object> args = request.arguments() == null ? Map.of() : request.arguments();
        String query = String.valueOf(args.getOrDefault("query", "")).trim();
        if (!(args.get("query") instanceof String) || query.isBlank() || query.length() > 2000) {
            throw new IllegalArgumentException("knowledge_search query is required");
        }
        List<String> scopes =
                args.get("knowledgeScopes") instanceof List<?> values
                        ? values.stream().map(String::valueOf).toList()
                        : List.of();
        int maxResults =
                args.get("maxResults") instanceof Number number
                        ? Math.max(1, Math.min(20, number.intValue()))
                        : 10;
        RetrievalRequest retrievalRequest =
                new RetrievalRequest(
                        query,
                        scopes,
                        List.of(),
                        null,
                        maxResults,
                        RetrievalRequest.StrategyHint.AUTO,
                        0,
                        List.of(),
                        0,
                        List.of(),
                        auxiliaryQueries(args));
        if (evidenceStore != null
                && request.runId() > 0
                && request.agentVersionId() != null
                && evidenceStore.available(
                        new io.github.illuseahashmap.knowledge.retrieval.application.port
                                .RunEvidenceStorePort.Access(
                                request.tenantCode(),
                                request.runId(),
                                request.agentVersionId(),
                                request.principalId()))) {
            retrievalRequest =
                    retrievalRequest.withRunEvidenceContext(
                            new io.github.illuseahashmap.knowledge.retrieval.domain
                                    .RunEvidenceContext(
                                    request.runId(),
                                    request.agentVersionId(),
                                    request.principalId(),
                                    request.idempotencyKey()));
        }
        RetrievalResult result;
        try {
            result =
                    request.agentVersionId() == null
                            ? useCase.search(retrievalRequest)
                            : useCase.searchForAgent(
                                    retrievalRequest,
                                    request.tenantCode(),
                                    request.agentVersionId(),
                                    request.principalId());
        } catch (EmbeddingModelException exception) {
            throw new AgentExecutionException(
                    new AgentFailure(
                            exception.errorCode(),
                            exception.retryable()
                                    ? AgentFailureCategory.PROVIDER_TRANSIENT
                                    : AgentFailureCategory.PROVIDER_PERMANENT,
                            exception.retryable(),
                            ResultStatus.FAILED,
                            exception.retryable() ? "知识向量服务暂时不可用，系统将按策略重试" : "知识向量服务配置或响应不满足契约"),
                    exception);
        }
        boolean resumable =
                result.continuation() != null
                        && result.status()
                                == io.github.illuseahashmap.knowledge.retrieval.domain
                                        .RetrievalStatus.PARTIAL;
        if (!resumable
                && (result.abstained()
                        || result.status()
                                != io.github.illuseahashmap.knowledge.retrieval.domain
                                        .RetrievalStatus.SUCCESS)) {
            ResultStatus resultStatus =
                    switch (result.status()) {
                        case EMPTY -> ResultStatus.EMPTY;
                        case PARTIAL -> ResultStatus.PARTIAL;
                        case REJECTED -> ResultStatus.REJECTED;
                        case FAILED -> ResultStatus.FAILED;
                        case SUCCESS -> ResultStatus.REJECTED;
                    };
            throw new AgentExecutionException(
                    new AgentFailure(
                            "KNOWLEDGE_EVIDENCE_INSUFFICIENT",
                            AgentFailureCategory.RESULT_POLICY,
                            false,
                            resultStatus,
                            "Knowledge search did not provide sufficient authorized evidence"));
        }
        try {
            var payload =
                    new java.util.LinkedHashMap<String, Object>(
                            Map.of(
                                    "status", result.status().name(),
                                    "traceId", result.retrievalTraceId(),
                                    "strategy", result.strategy(),
                                    "citations",
                                            result.citations().stream()
                                                    .map(
                                                            c ->
                                                                    Map.of(
                                                                            "citationId",
                                                                            c.citationId(),
                                                                            "reference",
                                                                            c.reference()))
                                                    .toList(),
                                    "evidence", result.evidence(),
                                    "warnings", result.warnings(),
                                    "abstained", result.abstained()));
            if (result.continuation() != null) {
                payload.put("continuation", result.continuation());
                payload.put(
                        "readInstruction",
                        "Use READ_PAGE with this tool receipt reference and pointer /_continuation/"
                                + result.continuation().snapshotRef()
                                + "/directory. Read required groups through their final page before"
                                + " concluding.");
            }
            String output = objectMapper.writeValueAsString(payload);
            if (output.length() > MAX_OUTPUT_CHARS && result.continuation() != null) {
                payload.put("evidence", List.of());
                payload.put("citations", List.of());
                payload.put("status", "PARTIAL");
                payload.put("abstained", true);
                output = objectMapper.writeValueAsString(payload);
            }
            // Never truncate a qualifier or claim complete citations for omitted text.
            if (output.length() > MAX_OUTPUT_CHARS) {
                throw new AgentExecutionException(
                        new AgentFailure(
                                "KNOWLEDGE_EVIDENCE_BUDGET_EXCEEDED",
                                AgentFailureCategory.RESULT_POLICY,
                                false,
                                ResultStatus.PARTIAL,
                                "完整证据超出工具输出预算，请缩小检索范围后重试"));
            }
            return new Result(output, request.idempotencyKey());
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(
                    "Knowledge retrieval result cannot be serialized", exception);
        }
    }
}
