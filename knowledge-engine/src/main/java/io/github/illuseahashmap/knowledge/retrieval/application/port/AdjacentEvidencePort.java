package io.github.illuseahashmap.knowledge.retrieval.application.port;

import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalRequest;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalResult;

/** Expansion runs after ranking/grounding and before durable trace publication. */
public interface AdjacentEvidencePort {
    default java.util.Optional<RetrievalResult> resume(String tenant, RetrievalRequest request) {
        return java.util.Optional.empty();
    }

    RetrievalResult expand(
            String tenant, RetrievalRequest authorizedRequest, RetrievalResult result);
}
