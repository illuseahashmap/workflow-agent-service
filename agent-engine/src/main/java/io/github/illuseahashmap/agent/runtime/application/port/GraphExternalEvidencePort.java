package io.github.illuseahashmap.agent.runtime.application.port;

import io.github.illuseahashmap.agent.runtime.application.graph.GraphMemory;
import io.github.illuseahashmap.agent.runtime.application.graph.RunMemoryContent;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.ToolFact;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;

/** Host-owned external originals. Reads use the same durable graph intent and quotas. */
public interface GraphExternalEvidencePort {
    GraphExternalEvidencePort NONE = new GraphExternalEvidencePort() {};

    default boolean supports(ToolFact source, String pointer) {
        return false;
    }

    default RunMemoryContent.Page read(
            AuthorizedRun run, ToolFact source, GraphMemory.Action action) {
        throw new IllegalArgumentException("MISSING_FIELD");
    }

    /** Called only when the page receipt was durably published, inside its transaction. */
    default void delivered(
            AuthorizedRun run, ToolFact source, String operationId, RunMemoryContent.Page page) {}

    /** Bounded host navigation, separately budgeted from optional original previews. */
    default java.util.Map<String, Object> navigation(ToolFact source) {
        return java.util.Map.of();
    }

    record Original(String source, String title, String text) {}

    default java.util.List<Original> originals(AuthorizedRun run, ToolFact source) {
        return java.util.List.of();
    }

    /** Verification-only projection; must not replace the immutable original receipt. */
    default ToolFact verificationFact(AuthorizedRun run, ToolFact source, boolean finalValidation) {
        return source;
    }
}
