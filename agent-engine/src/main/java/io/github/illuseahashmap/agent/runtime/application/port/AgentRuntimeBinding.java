package io.github.illuseahashmap.agent.runtime.application.port;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.github.illuseahashmap.workflow.shared.exception.BusinessException;
import io.github.illuseahashmap.workflow.shared.exception.ErrorCode;

public interface AgentRuntimeBinding extends AgentRunBackendRouter {
    Configuration read(String tenant, long version);

    Configuration configure(String tenant, long version, Configuration configuration, String actor);

    /** A disabled command is explicit. An absent command leaves the current draft limits intact. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record FamilyBudget(boolean enabled, Long maxTokens, Long maxCostMicros) {
        private static final long MAXIMUM = 1_000_000_000_000L;

        void validate(String backend) {
            if (enabled ? !"LANGGRAPH".equals(backend) || !inRange(maxTokens) || !inRange(maxCostMicros)
                    : maxTokens != null || maxCostMicros != null) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "Invalid family budget");
            }
        }

        private static boolean inRange(Long value) {
            return value != null && value > 0 && value <= MAXIMUM;
        }
    }

    public record Configuration(
            String backend,
            String artifactDigest,
            int stateSchemaVersion,
            int maxModelCalls,
            int maxToolCalls,
            @JsonInclude(JsonInclude.Include.NON_NULL) FamilyBudget familyBudget) {
        public Configuration(String backend, String artifactDigest, int stateSchemaVersion,
                int maxModelCalls, int maxToolCalls) {
            this(backend, artifactDigest, stateSchemaVersion, maxModelCalls, maxToolCalls, null);
        }

        public Configuration withFamilyBudget(FamilyBudget limits) {
            return new Configuration(backend, artifactDigest, stateSchemaVersion, maxModelCalls, maxToolCalls, limits);
        }

        public static Configuration nativeRuntime() {
            return new Configuration("NATIVE", null, 2, 16, 8);
        }

        public void validate() {
            if (familyBudget != null) {
                familyBudget.validate(backend);
            }
            if (!("NATIVE".equals(backend) || "LANGGRAPH".equals(backend))
                    || stateSchemaVersion != 2
                    || maxModelCalls < 1
                    || maxModelCalls > 100
                    || maxToolCalls < 0
                    || maxToolCalls > 200
                    || ("NATIVE".equals(backend)
                            ? artifactDigest != null
                            : artifactDigest == null || !artifactDigest.matches("[a-f0-9]{64}"))) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "Invalid runtime configuration");
            }
        }
    }
}
