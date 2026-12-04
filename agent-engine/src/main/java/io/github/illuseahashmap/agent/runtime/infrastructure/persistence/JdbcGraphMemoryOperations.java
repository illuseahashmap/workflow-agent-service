package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Decision;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Receipt;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.ToolIntent;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphMemory;
import io.github.illuseahashmap.agent.runtime.application.graph.RunMemoryContent;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.ToolFact;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** All publication methods execute under the current Run lock; computation executes outside it. */
final class JdbcGraphMemoryOperations {
    private final NamedParameterJdbcTemplate jdbc;
    private final GraphGatewayCodec codec;

    JdbcGraphMemoryOperations(NamedParameterJdbcTemplate jdbc, GraphGatewayCodec codec) {
        this.jdbc = jdbc;
        this.codec = codec;
    }

    private MapSqlParameterSource key(AuthorizedRun run) {
        return new MapSqlParameterSource("tenant", run.binding().tenantCode())
                .addValue("run", run.binding().runId());
    }

    String text(Object o) {
        return new String(codec.write(o), StandardCharsets.UTF_8);
    }

    <T> T read(String text, Class<T> type) {
        return codec.read(text.getBytes(StandardCharsets.UTF_8), type);
    }

    record Intent(
            GraphMemory.Action action, String snapshot, List<String> sources, int byteLimit) {}

    boolean admit(AuthorizedRun run, Invocation request, GraphMemory.Policy policy) {
        String type;
        if (request.operationId().startsWith("summary:") && "MODEL".equals(request.kind())) {
            type = "SUMMARY";
        } else if ("READ_RESULT".equals(request.kind())) {
            require(request.tool() != null && GraphMemory.localTool(request.tool().toolCode()));
            type =
                    GraphMemory.SEARCH_TOOL.equals(request.tool().toolCode())
                            ? "HISTORY_SEARCH"
                            : GraphMemory.PAGE_TOOL.equals(request.tool().toolCode())
                                    ? "PAGE_READ"
                                    : "LEGACY_READ";
        } else {
            return true;
        }
        var key =
                key(run).addValue("op", request.operationId())
                        .addValue("digest", codec.fingerprint(request))
                        .addValue("type", type);
        var old =
                jdbc.query(
                        "SELECT request_digest,operation_type FROM agent_graph_memory_operation"
                                + " WHERE tenant_code=:tenant AND run_id=:run AND operation_id=:op",
                        key,
                        (rs, n) -> List.of(rs.getString(1), rs.getString(2)));
        if (!old.isEmpty()) {
            require(old.getFirst().equals(List.of(codec.fingerprint(request), type)));
            return true;
        }
        long closed =
                jdbc.queryForObject(
                        "SELECT count(*) FROM agent_graph_memory_operation WHERE"
                                + " tenant_code=:tenant AND run_id=:run AND limited",
                        key,
                        Long.class);
        closed +=
                jdbc.queryForObject(
                        "SELECT count(*) FROM agent_graph_memory_result WHERE tenant_code=:tenant"
                                + " AND run_id=:run AND status='MEMORY_LIMIT'",
                        key,
                        Long.class);
        closed +=
                jdbc.queryForObject(
                        "SELECT count(*) FROM agent_graph_read_result WHERE tenant_code=:tenant AND"
                                + " run_id=:run AND status='MEMORY_LIMIT'",
                        key,
                        Long.class);
        if (closed > 0 && !"SUMMARY".equals(type)) {
            return false;
        }
        long count =
                jdbc.queryForObject(
                        "SELECT count(*) FROM agent_graph_memory_operation WHERE"
                            + " tenant_code=:tenant AND run_id=:run AND (operation_type=:type OR"
                            + " (:type IN ('PAGE_READ','LEGACY_READ') AND operation_type IN"
                            + " ('PAGE_READ','LEGACY_READ')))",
                        key,
                        Long.class);
        int limit =
                "HISTORY_SEARCH".equals(type)
                        ? policy.limits().searchCalls()
                        : "SUMMARY".equals(type)
                                ? policy.limits().summaryCalls()
                                : policy.limits().pageCalls();
        if (count >= limit && "SUMMARY".equals(type)) {
            return false;
        }
        jdbc.update(
                "INSERT INTO agent_graph_memory_operation"
                        + " VALUES(:tenant,:run,:op,:digest,:type,:limited)",
                key.addValue("limited", count >= limit));
        return true;
    }

    void saveIntent(
            AuthorizedRun run,
            Invocation request,
            ToolIntent intent,
            GraphMemory.Action action,
            List<ToolFact> facts) {
        RunMemoryContent.checkContextSources(facts);
        if (action.reference() != null) {
            require(facts.stream().anyMatch(f -> f.receiptRef().equals(action.reference())));
        }
        if (action.cursor() != null) {
            resolveCursor(run, action, facts);
        }
        String manifest =
                jdbc.queryForObject(
                        "SELECT manifest_json FROM agent_graph_memory_delivery WHERE"
                                + " tenant_code=:tenant AND run_id=:run AND operation_id=:op",
                        key(run).addValue("op", request.operationId()),
                        String.class);
        var budget = read(manifest, com.fasterxml.jackson.databind.JsonNode.class);
        // Freeze a conservative allowance for JSON escaping plus next-turn protocol/checklist
        // growth.
        int byteLimit =
                Math.max(
                        256,
                        Math.min(
                                24000,
                                (budget.path("input_allowance").asInt()
                                                - budget.path("fixed_input_estimate").asInt()
                                                - 1024)
                                        / 2));
        jdbc.update(
                "INSERT INTO agent_graph_memory_intent"
                    + " VALUES(:tenant,:run,:intent,:model,:tool,:action,:snapshot,:sources,:bytes)",
                key(run).addValue("intent", intent.argumentsRef())
                        .addValue("model", request.operationId())
                        .addValue("tool", intent.toolCode())
                        .addValue("action", text(action))
                        .addValue("snapshot", RunMemoryContent.snapshot(facts))
                        .addValue(
                                "sources", text(facts.stream().map(ToolFact::receiptRef).toList()))
                        .addValue("bytes", byteLimit));
    }

    Intent intent(AuthorizedRun run, Invocation request, List<ToolFact> facts) {
        require(
                request.tool() != null
                        && request.operationId().equals("read:" + request.tool().argumentsRef()));
        var rows =
                jdbc.query(
                        "SELECT * FROM agent_graph_memory_intent WHERE tenant_code=:tenant AND"
                                + " run_id=:run AND intent_ref=:ref",
                        key(run).addValue("ref", request.tool().argumentsRef()),
                        (rs, n) -> {
                            require(
                                    rs.getString("tool_code").equals(request.tool().toolCode())
                                            && GraphGatewayCodec.sha256(rs.getString("action_json"))
                                                    .equals(request.tool().argumentsDigest()));
                            return new Intent(
                                    read(rs.getString("action_json"), GraphMemory.Action.class),
                                    rs.getString("snapshot_digest"),
                                    List.of(read(rs.getString("sources_json"), String[].class)),
                                    rs.getInt("result_byte_limit"));
                        });
        require(rows.size() == 1);
        var intent = rows.getFirst();
        require(intent.snapshot().equals(RunMemoryContent.snapshot(facts)));
        return intent;
    }

    GraphMemory.Action resolveCursor(
            AuthorizedRun run, GraphMemory.Action action, List<ToolFact> facts) {
        if (action.cursor() == null) {
            return action;
        }
        var rows =
                jdbc.query(
                        "SELECT * FROM agent_graph_memory_cursor WHERE tenant_code=:tenant AND"
                                + " run_id=:run AND cursor_id=:cursor",
                        key(run).addValue("cursor", action.cursor()),
                        (rs, n) -> {
                            String source = rs.getString("source_ref");
                            String digest = rs.getString("source_digest");
                            require(
                                    facts.stream()
                                            .anyMatch(
                                                    f ->
                                                            f.receiptRef().equals(source)
                                                                    && f.outputDigest()
                                                                            .equals(digest)));
                            return new GraphMemory.Action(
                                    "READ_PAGE",
                                    source,
                                    rs.getString("pointer"),
                                    null,
                                    null,
                                    0,
                                    rs.getInt("next_offset"),
                                    rs.getInt("page_size"));
                        });
        require(rows.size() == 1);
        return rows.getFirst();
    }

    Receipt existing(AuthorizedRun run, Invocation request) {
        var rows =
                jdbc.query(
                        "SELECT receipt_json FROM agent_graph_memory_result WHERE"
                                + " tenant_code=:tenant AND run_id=:run AND operation_id=:op",
                        key(run).addValue("op", request.operationId()),
                        (rs, n) -> read(rs.getString(1), Receipt.class));
        if (rows.isEmpty()) {
            return null;
        }
        require(rows.getFirst().requestDigest().equals(codec.fingerprint(request)));
        return rows.getFirst();
    }

    Map<String, String> projections(AuthorizedRun run, List<ToolFact> facts) {
        var result = new LinkedHashMap<String, String>();
        for (var fact : facts) {
            var rows =
                    jdbc.query(
                            "SELECT source_digest,body FROM agent_graph_memory_projection WHERE"
                                    + " tenant_code=:tenant AND run_id=:run AND source_ref=:source",
                            key(run).addValue("source", fact.receiptRef()),
                            (rs, n) -> List.of(rs.getString(1), rs.getString(2)));
            if (!rows.isEmpty()) {
                require(rows.getFirst().getFirst().equals(fact.outputDigest()));
                result.put(fact.receiptRef(), rows.getFirst().get(1));
            }
        }
        return result;
    }

    void saveProjections(AuthorizedRun run, List<ToolFact> facts, Map<String, String> built) {
        for (var fact : facts) {
            if (built.containsKey(fact.receiptRef())) {
                jdbc.update(
                        "INSERT INTO agent_graph_memory_projection"
                                + " VALUES(:tenant,:run,:source,:digest,1,:body) ON CONFLICT DO"
                                + " NOTHING",
                        key(run).addValue("source", fact.receiptRef())
                                .addValue("digest", fact.outputDigest())
                                .addValue("body", built.get(fact.receiptRef())));
            }
        }
    }

    record Computation(Object result, Map<String, String> projections) {}

    Computation compute(
            GraphMemory.Action action,
            List<ToolFact> facts,
            int byteLimit,
            Map<String, String> cached) {
        try {
            RunMemoryContent.checkSources(facts);
            if (GraphMemory.SEARCH_TOOL.equals(action.toolCode())) {
                var projected = new java.util.ArrayList<RunMemoryContent.Field>();
                var built = new LinkedHashMap<String, String>();
                for (var fact : facts) {
                    var fields =
                            cached.containsKey(fact.receiptRef())
                                    ? RunMemoryContent.decodeProjection(
                                            cached.get(fact.receiptRef()))
                                    : RunMemoryContent.project(List.of(fact));
                    projected.addAll(fields);
                    if (!cached.containsKey(fact.receiptRef())) {
                        built.put(fact.receiptRef(), RunMemoryContent.encodeProjection(fields));
                    }
                }
                var result =
                        RunMemoryContent.searchProjected(
                                projected,
                                RunMemoryContent.snapshot(facts),
                                action.query(),
                                action.limit(),
                                byteLimit,
                                1);
                return new Computation(result, Map.copyOf(built));
            }
            var original =
                    facts.stream()
                            .filter(f -> f.receiptRef().equals(action.reference()))
                            .findFirst()
                            .orElseThrow();
            return new Computation(
                    RunMemoryContent.page(
                            original,
                            action.pointer(),
                            action.startCodePoint(),
                            action.pageCodePoints()),
                    Map.of());
        } catch (IllegalArgumentException failure) {
            String status = failure.getMessage();
            require(
                    Set.of(
                                    "MISSING_FIELD",
                                    "NOT_JSON",
                                    "INDEX_FAILED",
                                    "INDEX_LIMIT_EXCEEDED",
                                    "CONTEXT_DENIED",
                                    "INVALID_OFFSET")
                            .contains(status));
            // Failure is a terminal receipt, not an empty successful search. Do not publish
            // partial projections when any source could not be decoded or indexed.
            return new Computation(Map.of("status", status, "complete", false), Map.of());
        }
    }

    Receipt publish(
            AuthorizedRun run, Invocation request, GraphMemory.Action action, Object computed) {
        var old = existing(run, request);
        if (old != null) {
            return old;
        }
        String content = text(computed);
        boolean limited =
                Boolean.TRUE.equals(
                        jdbc.queryForObject(
                                "SELECT limited FROM agent_graph_memory_operation WHERE"
                                    + " tenant_code=:tenant AND run_id=:run AND operation_id=:op",
                                key(run).addValue("op", request.operationId()),
                                Boolean.class));
        var policy = new JdbcGraphMemoryStore(jdbc, codec).policy(run);
        long used =
                jdbc.queryForObject(
                        "SELECT COALESCE(sum(octet_length(content)),0) FROM"
                                + " agent_graph_memory_result WHERE tenant_code=:tenant AND"
                                + " run_id=:run",
                        key(run),
                        Long.class);
        used +=
                jdbc.queryForObject(
                        "SELECT COALESCE(sum(octet_length(content)),0) FROM agent_graph_read_result"
                                + " WHERE tenant_code=:tenant AND run_id=:run",
                        key(run),
                        Long.class);
        String cursor = null;
        if (computed instanceof RunMemoryContent.Page page && page.hasMore()) {
            cursor = "page-cursor:" + UUID.randomUUID();
            var envelope = read(content, com.fasterxml.jackson.databind.JsonNode.class);
            ((com.fasterxml.jackson.databind.node.ObjectNode) envelope).put("next_cursor", cursor);
            content = text(envelope);
        }
        if (limited
                || used + content.getBytes(StandardCharsets.UTF_8).length
                        > policy.limits().readBytes()) {
            content = text(Map.of("status", "MEMORY_LIMIT", "complete", false));
            cursor = null;
        } else if (computed instanceof RunMemoryContent.Page
                && content.getBytes(StandardCharsets.UTF_8).length > 8192) {
            content = text(Map.of("status", "CONTEXT_DENIED", "complete", false));
            cursor = null;
        }
        if (cursor != null && computed instanceof RunMemoryContent.Page page) {
            jdbc.update(
                    "INSERT INTO agent_graph_memory_cursor"
                        + " VALUES(:tenant,:run,:cursor,:op,:source,:digest,:pointer,:offset,:size,1)",
                    key(run).addValue("cursor", cursor)
                            .addValue("op", request.operationId())
                            .addValue("source", page.source())
                            .addValue("digest", page.sourceDigest())
                            .addValue("pointer", page.pointer())
                            .addValue("offset", page.end())
                            .addValue("size", action.pageCodePoints()));
        }
        String status =
                read(content, com.fasterxml.jackson.databind.JsonNode.class)
                        .path("status")
                        .asText();
        String ref =
                (GraphMemory.SEARCH_TOOL.equals(action.toolCode())
                                ? "search-context:"
                                : "page-context:")
                        + UUID.randomUUID();
        var receipt =
                new Receipt(
                        codec.fingerprint(run.binding()),
                        request.operationId(),
                        codec.fingerprint(request),
                        "read-receipt:" + UUID.randomUUID(),
                        new Decision(List.of(), ref),
                        null);
        jdbc.update(
                "INSERT INTO agent_graph_memory_result"
                        + " VALUES(:tenant,:run,:op,:intent,:ref,:status,:content,:receipt)",
                key(run).addValue("op", request.operationId())
                        .addValue("intent", request.tool().argumentsRef())
                        .addValue("ref", ref)
                        .addValue("status", status)
                        .addValue("content", content)
                        .addValue("receipt", text(receipt)));
        return receipt;
    }

    boolean deliveredSuccessfully(AuthorizedRun run, Invocation request) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "SELECT status IN ('OK','EMPTY') FROM agent_graph_memory_result"
                                + " WHERE tenant_code=:tenant AND run_id=:run AND operation_id=:op",
                        key(run).addValue("op", request.operationId()),
                        Boolean.class));
    }

    String readReceipt(AuthorizedRun run, ToolIntent tool) {
        var rows =
                jdbc.query(
                        "SELECT receipt_json FROM agent_graph_memory_result WHERE"
                                + " tenant_code=:tenant AND run_id=:run AND intent_ref=:intent",
                        key(run).addValue("intent", tool.argumentsRef()),
                        (rs, n) -> read(rs.getString(1), Receipt.class));
        require(rows.size() == 1);
        return rows.getFirst().receiptRef();
    }

    GraphMemory.Read context(
            AuthorizedRun run, Invocation request, String ref, List<ToolFact> facts) {
        var rows =
                jdbc.query(
                        "SELECT r.*,i.sources_json FROM agent_graph_memory_result r JOIN"
                            + " agent_graph_memory_intent i USING(tenant_code,run_id,intent_ref)"
                            + " WHERE r.tenant_code=:tenant AND r.run_id=:run AND r.reference=:ref",
                        key(run).addValue("ref", ref),
                        (rs, n) -> {
                            require(
                                    request.inputRefs()
                                            .contains(
                                                    read(
                                                                    rs.getString("receipt_json"),
                                                                    Receipt.class)
                                                            .receiptRef()));
                            require(
                                    facts.stream()
                                            .map(ToolFact::receiptRef)
                                            .toList()
                                            .containsAll(
                                                    List.of(
                                                            read(
                                                                    rs.getString("sources_json"),
                                                                    String[].class))));
                            return new GraphMemory.Read(
                                    ref, "", "", rs.getString("status"), rs.getString("content"));
                        });
        require(rows.size() == 1);
        return rows.getFirst();
    }
}
