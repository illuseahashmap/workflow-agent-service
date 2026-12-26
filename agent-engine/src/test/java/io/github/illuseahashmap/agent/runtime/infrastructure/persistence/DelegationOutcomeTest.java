package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class DelegationOutcomeTest {
    @Test
    void onlySettledTechnicalFailuresPermitReassignment() {
        assertThat(DelegationOutcome.canReassign("TIMED_OUT", "AGENT_DEADLINE_EXCEEDED")).isTrue();
        assertThat(DelegationOutcome.canReassign("FAILED", "GRAPH_LOGICAL_BUDGET_EXHAUSTED")).isTrue();
        for (String reason : new String[]{null, "GRAPH_MODEL_REJECTED", "GRAPH_DELEGATION_RESULT_CONFLICT",
                "AGENT_TOOL_NOT_AUTHORIZED", "NEW_UNKNOWN_REASON"}) {
            assertThat(DelegationOutcome.canReassign("FAILED", reason)).isFalse();
        }
        assertThat(DelegationOutcome.canReassign("CANCELLED", "GRAPH_LOGICAL_BUDGET_EXHAUSTED")).isFalse();
    }

    @Test
    void distinguishesRunStateFromSpecialistOpinion() {
        assertThat(DelegationOutcome.display("RUNNING", false, null)).isEqualTo("WAITING_HANDOFF");
        assertThat(DelegationOutcome.display("RUNNING", true, null)).isEqualTo("IN_PROGRESS");
        assertThat(DelegationOutcome.display("SUCCEEDED", false, "{\"approved\":false}")).isEqualTo("SUCCEEDED");
        assertThat(DelegationOutcome.opinion("{\"delegationStatus\":\"NOT_APPLICABLE\"}")).isEqualTo("NOT_APPLICABLE");
        for (String invalid : new String[]{null, "", "[]", "{}", "malformed", "{\"delegationStatus\":\"SUCCEEDED\"}",
                "{\"delegationStatus\":\"FAILED\",\"approved\":true}", "{\"delegationStatus\":null}"}) {
            assertThat(DelegationOutcome.opinion(invalid)).isEqualTo("UNVERIFIED");
        }
    }
}
