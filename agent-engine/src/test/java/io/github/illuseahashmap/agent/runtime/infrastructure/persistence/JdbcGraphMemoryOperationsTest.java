package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Binding;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.ToolIntent;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphMemory;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.ToolFact;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import java.util.List;
import java.util.Map;

class JdbcGraphMemoryOperationsTest {
    private final GraphGatewayCodec codec = new GraphGatewayCodec();
    private final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    private final JdbcGraphMemoryOperations operations = new JdbcGraphMemoryOperations(jdbc, codec);
    private final GraphMemory.Policy policy =
            new GraphMemory.Policy(
                    2, 512, 1024, new GraphMemory.Limits(32768, 1024, 512, 2, 1, 8192, 2));
    private final AuthorizedRun run =
            new AuthorizedRun(
                    new Binding(
                            "tenant",
                            1,
                            1,
                            "a".repeat(64),
                            2,
                            "input:1",
                            "subject:1",
                            9999999999999L,
                            10,
                            10),
                    1,
                    "user",
                    null,
                    "[]",
                    "[]");

    private ToolFact fact(String ref, String output) {
        return new ToolFact(ref, "lookup", "{}", output, GraphGatewayCodec.sha256(output));
    }

    @Test
    void malformedProjectionProducesPublishableFailureWithoutPartialIndex() {
        var action = new GraphMemory.Action("SEARCH_HISTORY", null, null, null, "service", 5, 0, 0);
        var facts =
                List.of(fact("r:1", "service available"), fact("r:2", "{\"body\":1,\"body\":2}"));
        var result = operations.compute(action, facts, 8192, Map.of());
        assertThat(result.result()).isEqualTo(Map.of("status", "NOT_JSON", "complete", false));
        assertThat(result.projections()).isEmpty();
        assertThat(operations.compute(action, facts, 8192, Map.of())).isEqualTo(result);
    }

    @Test
    void invalidCachedProjectionIsFailureRatherThanEmptySearch() {
        var result =
                operations.compute(
                        new GraphMemory.Action(
                                "SEARCH_HISTORY", null, null, null, "service", 5, 0, 0),
                        List.of(fact("r:1", "service available")),
                        8192,
                        Map.of("r:1", "{broken"));
        assertThat(result.result()).isEqualTo(Map.of("status", "INDEX_FAILED", "complete", false));
        assertThat(result.projections()).isEmpty();
    }

    @Test
    void successfulProjectionReplaysWithoutRebuilding() {
        var action = new GraphMemory.Action("SEARCH_HISTORY", null, null, null, "service", 5, 0, 0);
        var facts = List.of(fact("r:1", "service available"));
        var initial = operations.compute(action, facts, 8192, Map.of());
        var replay = operations.compute(action, facts, 8192, initial.projections());
        assertThat(replay.result()).isEqualTo(initial.result());
        assertThat(replay.projections()).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void firstLegacyReadOverQuotaAdmitsOneSoftLimitReceipt() {
        var request = legacyRequest();
        when(jdbc.query(anyString(), any(SqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), any(SqlParameterSource.class), eq(Long.class)))
                .thenReturn(0L, 0L, 0L, 1L);
        assertThat(operations.admit(run, request, policy)).isTrue();
        var parameters = ArgumentCaptor.forClass(SqlParameterSource.class);
        verify(jdbc)
                .update(contains("INSERT INTO agent_graph_memory_operation"), parameters.capture());
        assertThat(parameters.getValue().getValue("limited")).isEqualTo(true);
        assertThat(parameters.getValue().getValue("type")).isEqualTo("LEGACY_READ");
    }

    @Test
    @SuppressWarnings("unchecked")
    void admittedLegacyLimitReplaysWithoutNewQuotaCharge() {
        var request = legacyRequest();
        when(jdbc.query(anyString(), any(SqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of(List.of(codec.fingerprint(request), "LEGACY_READ")));
        assertThat(operations.admit(run, request, policy)).isTrue();
        verify(jdbc, never()).update(anyString(), any(SqlParameterSource.class));
        verify(jdbc, never())
                .queryForObject(anyString(), any(SqlParameterSource.class), eq(Long.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void legacyLimitedAdmissionPublishesEmptyMemoryLimitNotOriginal() {
        var request = legacyRequest();
        when(jdbc.query(anyString(), any(SqlParameterSource.class), any(RowMapper.class)))
                .thenAnswer(
                        call -> {
                            String sql = call.getArgument(0);
                            if (sql.contains("agent_graph_memory_policy")) {
                                return List.of(policy);
                            }
                            if (sql.contains("SELECT source_ref,pointer")) {
                                return List.of(
                                        new GraphMemory.ReadAction("READ_RESULT", "r:1", ""));
                            }
                            return List.of();
                        });
        when(jdbc.queryForObject(anyString(), any(SqlParameterSource.class), eq(Boolean.class)))
                .thenReturn(true);
        when(jdbc.queryForObject(anyString(), any(SqlParameterSource.class), eq(Long.class)))
                .thenReturn(0L);
        new JdbcGraphMemoryStore(jdbc, codec)
                .readResult(run, request, List.of(fact("r:1", "private original")));
        var parameters = ArgumentCaptor.forClass(SqlParameterSource.class);
        verify(jdbc).update(contains("INSERT INTO agent_graph_read_result"), parameters.capture());
        assertThat(parameters.getValue().getValue("status")).isEqualTo("MEMORY_LIMIT");
        assertThat(parameters.getValue().getValue("content")).isEqualTo("");
    }

    private Invocation legacyRequest() {
        var action = new GraphMemory.ReadAction("READ_RESULT", "r:1", "");
        return new Invocation(
                "READ_RESULT",
                "read:intent:1",
                List.of("input:1"),
                new ToolIntent(
                        GraphMemory.READ_TOOL,
                        "intent:1",
                        GraphGatewayCodec.sha256(codec.write(action))));
    }
}
