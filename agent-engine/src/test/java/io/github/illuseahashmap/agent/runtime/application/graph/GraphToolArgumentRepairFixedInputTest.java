package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.AgentOutputSchemaValidator;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic offline checks over the two historical rejected knowledge_search proposals. The
 * fixture's expected repair shape is test-only; the live diagnostic never reads it.
 */
class GraphToolArgumentRepairFixedInputTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final GraphGatewayCodec CODEC = new GraphGatewayCodec();
    private static final Path FIXTURE =
            Path.of("../docs/fixtures/demos/support-escalation-v1/tool-argument-repair-fixed-input.json");

    @Test
    void bothHistoricalProposalsAreRejectedAndTheExpectedShapePassesPreservedAndSchema() throws Exception {
        JsonNode fixture = fixture();
        AgentOutputSchemaValidator schemas = new AgentOutputSchemaValidator(MAPPER);
        JsonNode frozen = parse(fixture.path("tool").path("inputSchema").asText());
        JsonNode current = parse(fixture.path("tool").path("currentInputSchema").asText());
        assertThat(cases(fixture).size()).isEqualTo(2);

        for (JsonNode item : cases(fixture)) {
            String caseId = item.path("caseId").asText();
            ModelProviderResponse original = response(item.path("originalResponse"));
            assertThat(CODEC.fingerprint(item.path("originalResponse")))
                    .as(caseId + " original response hash")
                    .isEqualTo(item.path("originalResponseSha256").asText());
            assertThat(GraphGatewayCodec.sha256(original.content()))
                    .as(caseId + " original content hash")
                    .isEqualTo(item.path("originalContentSha256").asText());
            assertThat(CODEC.fingerprint(item.path("inputSnapshot")))
                    .as(caseId + " input snapshot hash")
                    .isEqualTo(item.path("inputSnapshotSha256").asText());
            assertThat(schemaResult(schemas, frozen, original))
                    .as(caseId + " frozen Schema rejects the original")
                    .isEqualTo("AGENT_INPUT_SCHEMA_INVALID");
            assertThat(schemaResult(schemas, current, original))
                    .as(caseId + " current Schema rejects the original")
                    .isEqualTo("AGENT_INPUT_SCHEMA_INVALID");
            // Shape preservation alone never approves the unchanged rejected proposal.
            assertThatCode(
                            () ->
                                    GraphToolArgumentRepair.requirePreserved(
                                            new GraphToolArgumentRepair.Context(original), original))
                    .doesNotThrowAnyException();

            String expectedContent =
                    item.path("offlineExpectedRepair").path("repairedContent").asText();
            assertThat(GraphGatewayCodec.sha256(expectedContent))
                    .as(caseId + " expected repair content hash")
                    .isEqualTo(
                            item.path("offlineExpectedRepair")
                                    .path("repairedContentSha256")
                                    .asText());
            ModelProviderResponse expected = withContent(original, expectedContent);
            assertThatCode(
                            () ->
                                    GraphToolArgumentRepair.requirePreserved(
                                            new GraphToolArgumentRepair.Context(original), expected))
                    .as(caseId + " expected shape only")
                    .doesNotThrowAnyException();
            assertThat(schemaResult(schemas, frozen, expected))
                    .as(caseId + " expected repair passes frozen Schema")
                    .isEqualTo("ACCEPTED");
            assertThat(schemaResult(schemas, current, expected))
                    .as(caseId + " expected repair passes current Schema")
                    .isEqualTo("ACCEPTED");
            assertOnlyAuxiliaryShapeChanged(original, expected);
        }
    }

    @Test
    void changingValuesFieldsToolsOrSiblingOrderIsRejected() throws Exception {
        JsonNode fixture = fixture();
        AgentOutputSchemaValidator schemas = new AgentOutputSchemaValidator(MAPPER);
        JsonNode frozen = parse(fixture.path("tool").path("inputSchema").asText());
        List<ObjectNode> repaired = new ArrayList<>();
        for (JsonNode item : cases(fixture)) {
            ModelProviderResponse original = response(item.path("originalResponse"));
            ObjectNode expected = (ObjectNode) parse(
                    item.path("offlineExpectedRepair").path("repairedContent").asText());
            repaired.add(expected);
            ModelProviderResponse expectedResponse = withContent(original, expected.toString());
            assertThat(schemaResult(schemas, frozen, expectedResponse)).isEqualTo("ACCEPTED");

            ObjectNode arguments =
                    (ObjectNode) call(expected).path("arguments");
            // Value change: still a valid Schema array, but the scalar value is not preserved.
            ObjectNode changedValue = expected.deepCopy();
            ((ArrayNode) call(changedValue).path("arguments").path("auxiliaryQueries")).set(
                    0, MAPPER.getNodeFactory().textNode("changed topic"));
            assertNotPreserved(original, changedValue, "changed value");
            // Field removal and addition are value/structure changes.
            ObjectNode removed = expected.deepCopy();
            ((ObjectNode) call(removed).path("arguments")).remove("auxiliaryQueries");
            assertNotPreserved(original, removed, "removed field");
            ObjectNode added = expected.deepCopy();
            ((ObjectNode) call(added).path("arguments")).put("extra", true);
            assertNotPreserved(original, added, "added field");
            // Tool replacement is rejected before any value comparison.
            ObjectNode replacedTool = expected.deepCopy();
            call(replacedTool).put("tool", "other_tool");
            assertNotPreserved(original, replacedTool, "replaced tool");
            // A final answer is not a tool call envelope.
            assertThatThrownBy(
                            () ->
                                    GraphToolArgumentRepair.requirePreserved(
                                            new GraphToolArgumentRepair.Context(original),
                                            withContent(original, "{\"decision\":\"READY_FOR_L2\"}")))
                    .as("final answer is not a tool repair")
                    .isInstanceOf(GraphGatewayException.class);
        }

        // Tool call order is part of the repair identity for a batch envelope.
        ObjectNode first = repaired.get(0).deepCopy();
        ObjectNode second = repaired.get(1).deepCopy();
        String batch = "{\"action\":\"TOOL_CALLS\",\"tools\":[" + first.toString() + ","
                + second.toString() + "]}";
        ModelProviderResponse originalBatch =
                new ModelProviderResponse(
                        batch,
                        "deepseek/deepseek-v4-flash",
                        "diagnostic",
                        "STOP",
                        0,
                        0,
                        0,
                        0);
        String swapped = "{\"action\":\"TOOL_CALLS\",\"tools\":[" + second.toString() + ","
                + first.toString() + "]}";
        assertThatThrownBy(
                        () ->
                                GraphToolArgumentRepair.requirePreserved(
                                        new GraphToolArgumentRepair.Context(originalBatch),
                                        withContent(originalBatch, swapped)))
                .as("batch sibling order")
                .isInstanceOf(GraphGatewayException.class);
    }

    @Test
    void incompleteOrSecondShapeEditCannotBeAcceptedWithoutAnotherRepair() throws Exception {
        JsonNode fixture = fixture();
        AgentOutputSchemaValidator schemas = new AgentOutputSchemaValidator(MAPPER);
        JsonNode frozen = parse(fixture.path("tool").path("inputSchema").asText());
        for (JsonNode item : cases(fixture)) {
            ModelProviderResponse original = response(item.path("originalResponse"));
            // The proposal itself is shape-preserved yet still fails the original Schema.
            assertThat(schemaResult(schemas, frozen, original))
                    .isEqualTo("AGENT_INPUT_SCHEMA_INVALID");

            // A "second shape repair" that also wraps the integer maxResults still preserves
            // values, but fails the original Schema; it cannot be accepted or retried.
            ObjectNode second = (ObjectNode) parse(
                    item.path("offlineExpectedRepair").path("repairedContent").asText());
            ObjectNode arguments = (ObjectNode) call(second).path("arguments");
            if (arguments.has("maxResults")) {
                int maxResults = arguments.path("maxResults").asInt();
                ArrayNode wrapped = MAPPER.createArrayNode();
                wrapped.add(maxResults);
                arguments.set("maxResults", wrapped);
            } else {
                arguments.put("maxResults", MAPPER.createArrayNode().add(10));
            }
            ModelProviderResponse secondResponse = withContent(original, second.toString());
            assertThatCode(
                            () ->
                                    GraphToolArgumentRepair.requirePreserved(
                                            new GraphToolArgumentRepair.Context(original),
                                            secondResponse))
                    .doesNotThrowAnyException();
            assertThat(schemaResult(schemas, frozen, secondResponse))
                    .isEqualTo("AGENT_INPUT_SCHEMA_INVALID");
        }
    }

    private static JsonNode fixture() throws Exception {
        return MAPPER.readTree(Files.readString(FIXTURE, StandardCharsets.UTF_8));
    }

    private static JsonNode cases(JsonNode fixture) {
        return fixture.path("cases");
    }

    private static JsonNode parse(String json) throws Exception {
        return MAPPER.readTree(json);
    }

    private static ModelProviderResponse response(JsonNode value) {
        return new ModelProviderResponse(
                textOrNull(value, "content"),
                textOrNull(value, "actual_model"),
                textOrNull(value, "provider_request_id"),
                textOrNull(value, "finish_reason"),
                value.path("input_tokens").asInt(),
                value.path("output_tokens").asInt(),
                value.path("reasoning_tokens").asInt(),
                value.path("latency_millis").asLong());
    }

    private static String textOrNull(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.path(field).asText() : null;
    }

    private static ModelProviderResponse withContent(
            ModelProviderResponse original, String content) {
        return new ModelProviderResponse(
                content,
                original.actualModel(),
                original.providerRequestId(),
                original.finishReason(),
                original.inputTokens(),
                original.outputTokens(),
                original.reasoningTokens(),
                original.latencyMillis());
    }

    private static ObjectNode call(JsonNode envelope) {
        if ("TOOL_CALL".equals(envelope.path("action").asText())) {
            return (ObjectNode) envelope;
        }
        return (ObjectNode) envelope.path("tools").get(0);
    }

    private static void assertNotPreserved(
            ModelProviderResponse original, JsonNode repairedContent, String label) {
        ModelProviderResponse repaired = withContent(original, repairedContent.toString());
        assertThatThrownBy(
                        () ->
                                GraphToolArgumentRepair.requirePreserved(
                                        new GraphToolArgumentRepair.Context(original), repaired))
                .as(label)
                .isInstanceOf(GraphGatewayException.class)
                .hasMessage("INVALID_REQUEST");
    }

    private static void assertOnlyAuxiliaryShapeChanged(
            ModelProviderResponse original, ModelProviderResponse repaired) throws Exception {
        JsonNode before = call(GraphToolArgumentRepair.envelope(original)).path("arguments");
        JsonNode after = call(GraphToolArgumentRepair.envelope(repaired)).path("arguments");
        assertThat(before.size()).isEqualTo(after.size());
        var fields = before.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            assertThat(after.has(field)).as(field).isTrue();
            if ("auxiliaryQueries".equals(field)) {
                assertThat(before.get(field).isTextual()).isTrue();
                assertThat(after.get(field).isArray()).isTrue();
                assertThat(after.get(field).size()).isEqualTo(1);
                assertThat(after.get(field).get(0).asText())
                        .isEqualTo(before.get(field).asText());
            } else {
                assertThat(after.get(field)).isEqualTo(before.get(field));
            }
        }
    }

    private static List<ParsedCall> calls(JsonNode envelope) {
        List<ParsedCall> result = new ArrayList<>();
        if ("TOOL_CALL".equals(envelope.path("action").asText())) {
            result.add(new ParsedCall(envelope.path("tool").asText(), envelope.path("arguments")));
        } else {
            for (JsonNode item : envelope.path("tools")) {
                result.add(new ParsedCall(item.path("tool").asText(), item.path("arguments")));
            }
        }
        return result;
    }

    private static String schemaResult(
            AgentOutputSchemaValidator schemas,
            JsonNode schema,
            ModelProviderResponse response) throws Exception {
        List<ParsedCall> parsed = calls(GraphToolArgumentRepair.envelope(response));
        for (ParsedCall call : parsed) {
            if (!"knowledge_search".equals(call.tool())) {
                return "UNKNOWN_TOOL";
            }
            try {
                schemas.validateInput(schema.toString(), call.arguments().toString());
            } catch (AgentExecutionException invalid) {
                return invalid.failure().errorCode();
            }
        }
        // Same as "ACCEPTED" only when at least one call was checked.
        return parsed.isEmpty() ? "EMPTY" : "ACCEPTED";
    }

    private record ParsedCall(String tool, JsonNode arguments) {}
}
