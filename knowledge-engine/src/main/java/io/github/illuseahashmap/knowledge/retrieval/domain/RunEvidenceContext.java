package io.github.illuseahashmap.knowledge.retrieval.domain;

/** Trusted execution context supplied by the governed tool, never by model arguments. */
public record RunEvidenceContext(
        long runId, long agentVersionId, String principalId, String operationId) {
    public RunEvidenceContext {
        if (runId < 1
                || agentVersionId < 1
                || principalId == null
                || principalId.isBlank()
                || principalId.length() > 128
                || operationId == null
                || operationId.isBlank()
                || operationId.length() > 256) {
            throw new IllegalArgumentException("Invalid Run evidence context");
        }
    }
}
