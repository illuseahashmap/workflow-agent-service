package io.github.illuseahashmap.knowledge.retrieval.application.port;

import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceReference;
import io.github.illuseahashmap.knowledge.retrieval.domain.KnowledgeNeighborRelation;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalRequest;

import java.util.List;

/** Durable, independently authorized candidate storage. Graph owns read admission and budgets. */
public interface RunEvidenceStorePort {
    default boolean available(Access access) {
        return false;
    }

    record Access(String tenantCode, long runId, long agentVersionId, String principalId) {}

    /** Full frozen groups for isolated verification. Does not mark delivery. */
    default List<Group> verificationGroups(Access access, String snapshotRef) {
        throw new IllegalStateException("Verification originals unavailable");
    }

    record Part(
            EvidenceReference reference,
            String documentDigest,
            String title,
            String text,
            int startUtf16,
            int endUtf16) {}

    record Group(
            int seedRank,
            EvidenceReference seed,
            List<Part> parts,
            boolean delivered,
            boolean required,
            List<KnowledgeNeighborRelation.Decision> relations) {
        public Group {
            parts = List.copyOf(parts);
            relations = List.copyOf(relations);
        }

        public Group(
                int seedRank,
                EvidenceReference seed,
                List<Part> parts,
                boolean delivered,
                boolean required) {
            this(seedRank, seed, parts, delivered, required, List.of());
        }
    }

    record Continuation(
            String snapshotRef,
            String digest,
            String directoryCursor,
            int groupCount,
            int omittedGroups,
            boolean requiredIncomplete,
            String expiresAt) {}

    record Page(
            String snapshotRef,
            String digest,
            String cursor,
            String nextCursor,
            String kind,
            String contentJson) {}

    record Coverage(List<EvidenceReference> references, boolean requiredCovered) {
        public Coverage {
            references = List.copyOf(references);
        }
    }

    Continuation save(String tenant, RetrievalRequest request, List<Group> groups);

    Continuation save(
            String tenant,
            RetrievalRequest request,
            List<Group> groups,
            List<List<EvidenceReference>> requiredEvidenceGroups);

    /** Same accepted operation returns its frozen snapshot, never silently searches again. */
    java.util.Optional<Continuation> find(String tenant, RetrievalRequest request);

    Page read(Access access, String snapshotRef, String cursor);

    void validate(Access access, String snapshotRef);

    /** Only the verified parent may reauthorize a committed child snapshot. Never returns evidence. */
    default void validateDelegated(Access child, long parentRunId, String snapshotRef) {
        throw new IllegalStateException("Delegated evidence validation unavailable");
    }

    /** Backend-only bounded canonical text; never put this full string in a tool result. */
    String text(Access access, String snapshotRef, String groupId);

    void recordDelivered(
            Access access,
            String snapshotRef,
            String groupId,
            int startCodePoint,
            int endCodePoint,
            String operationId);

    void assertRequiredCovered(Access access, String snapshotRef);

    List<EvidenceReference> coveredReferences(Access access, String snapshotRef);

    Coverage coverage(Access access, String snapshotRef);
}
