package io.github.illuseahashmap.agent.runtime.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

class AgentOutputSchemaValidatorTest {
    private static final Path DEMO = Path.of("../docs/fixtures/demos/support-escalation-v1");
    private final ObjectMapper json = new ObjectMapper();
    private final AgentOutputSchemaValidator validator = new AgentOutputSchemaValidator(json);
    private static final String SCHEMA =
            """
            {"type":"object","additionalProperties":false,"required":["action","decision"],
            "properties":{"action":{"type":"string","enum":["ANSWER","HUMAN_REVIEW"]},
            "decision":{"type":"string","enum":["ORDER_READY","ORDER_NOT_READY"]}}}
            """;

    @Test
    void acceptsPublishedBusinessVocabulary() {
        validator.validateDefinition(SCHEMA);
        validator.validateOutput(
                SCHEMA,
                """
                {"action":"ANSWER","decision":"ORDER_READY"}
                """);
        validator.validateOutput("{}", "{\"legacy\":true}");
        validator.validateOutput(null, "legacy plain text");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"action\":\"CONDITIONS_MET\",\"decision\":\"ORDER_READY\"}",
                "{\"action\":\"ANSWER\",\"decision\":\"All conditions met\"}",
                "{\"action\":\"ANSWER\",\"decision\":\"ORDER_READY\",\"extra\":true}",
                "{\"action\":\"ANSWER\",\"decision\":\"ORDER_READY\"} {}",
                "",
                "null"
            })
    void rejectsUnpublishedOrMalformedFinalAnswers(String content) {
        assertThatThrownBy(() -> validator.validateOutput(SCHEMA, content))
                .isInstanceOf(AgentExecutionException.class);
        assertThatThrownBy(() -> validator.validateInput(SCHEMA, content))
                .isInstanceOf(AgentExecutionException.class);
    }

    @Test
    void appliesNestedClosedObjectsArrayEnumsAndConstants() {
        String schema =
                """
                {"type":"array","items":{"type":"object","additionalProperties":false,
                "required":["state"],"properties":{"state":{"enum":[{"code":1}]},"tag":{"const":"v1"}}}}
                """;
        validator.validateDefinition(schema);
        validator.validateOutput(schema, "[{\"state\":{\"code\":1.0},\"tag\":\"v1\"}]");
        assertThatThrownBy(() -> validator.validateOutput(schema, "[{\"state\":{\"code\":2}}]"))
                .isInstanceOf(AgentExecutionException.class);
        assertThatThrownBy(
                        () ->
                                validator.validateOutput(
                                        schema, "[{\"state\":{\"code\":1},\"tag\":\"v2\"}]"))
                .isInstanceOf(AgentExecutionException.class);
        validator.validateOutput(
                "{\"additionalProperties\":{\"type\":\"integer\"}}", "{\"count\":1}");
        assertThatThrownBy(
                        () ->
                                validator.validateOutput(
                                        "{\"additionalProperties\":false}", "{\"count\":1}"))
                .isInstanceOf(AgentExecutionException.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"{\"enum\":[]}", "{\"enum\":\"ANSWER\"}", "{\"additionalProperties\":2}"})
    void rejectsMalformedConstraintsAtPublication(String schema) {
        assertThatThrownBy(() -> validator.validateDefinition(schema))
                .isInstanceOf(AgentExecutionException.class);
    }

    @Test
    void supportTicketsEnforceFieldLimitsInUnicodeCodePointsAndAllowMissingMaterial() throws IOException {
        String schema = Files.readString(DEMO.resolve("input.schema.json"));
        validator.validateDefinition(schema);
        ObjectNode input = json.createObjectNode();
        for (var sample : json.readTree(Files.readString(DEMO.resolve("cases.json")))) {
            input.set("ticket", sample.get("ticket"));
            validator.validateInput(schema, input.toString());
        }
        var ticket = (ObjectNode) input.get("ticket");
        String boundary = "x".repeat(1999) + "\uD83D\uDE00";
        ticket.put("request", boundary);
        validator.validateInput(schema, input.toString());
        ticket.put("request", boundary + "x");
        assertThatThrownBy(() -> validator.validateInput(schema, input.toString()))
                .isInstanceOfSatisfying(AgentExecutionException.class, error ->
                        assertThat(error.failure().errorCode()).isEqualTo("AGENT_INPUT_SCHEMA_INVALID"));
    }

    @Test
    void supportDecisionsRequireConsistentMissingItemsAndDistinctNonemptyCitations() throws IOException {
        String schema = Files.readString(DEMO.resolve("output.schema.json"));
        validator.validateDefinition(schema);
        var result = (ObjectNode) json.readTree("""
                {"decision":"READY_FOR_L2","summary":"Ready","customerCommunication":"Follow up",
                 "missingItems":[],"citations":["policy","agreement"]}
                """);
        validator.validateOutput(schema, result.toString());
        result.put("decision", "NEED_INFORMATION");
        rejectsOutput(schema, result);
        result.putArray("missingItems").add("occurredAt");
        validator.validateOutput(schema, result.toString());
        result.put("decision", "READY_FOR_L2");
        rejectsOutput(schema, result);
        result.put("decision", "REVIEW_SERVICE_SCOPE");
        validator.validateOutput(schema, result.toString());
        result.putArray("citations");
        rejectsOutput(schema, result);
        result.putArray("citations").add("");
        rejectsOutput(schema, result);
        result.putArray("citations").add("policy").add("policy");
        rejectsOutput(schema, result);
        result.putArray("citations").add("policy");
        result.put("summary", "");
        rejectsOutput(schema, result);
    }

    private void rejectsOutput(String schema, ObjectNode result) {
        assertThatThrownBy(() -> validator.validateOutput(schema, result.toString()))
                .isInstanceOfSatisfying(AgentExecutionException.class, error ->
                        assertThat(error.failure().errorCode()).isEqualTo("AGENT_OUTPUT_SCHEMA_INVALID"));
    }

    @Test
    void conditionalBranchesComposeWithOneOfAndDoNotEnforceInactiveRules() {
        String schema = """
                {"oneOf":[{"type":"array"},{"type":"string"}],
                 "if":{"type":"string"},"then":{"minLength":1},"else":{"minItems":1}}
                """;
        validator.validateDefinition(schema);
        validator.validateOutput(schema, "[1]");
        validator.validateOutput(schema, "\"a\"");
        for (String invalid : new String[] {"[]", "\"\"", "true"}) {
            assertThatThrownBy(() -> validator.validateOutput(schema, invalid))
                    .isInstanceOf(AgentExecutionException.class);
        }
        validator.validateOutput("{\"then\":false}", "null");
        assertThatThrownBy(() -> validator.validateOutput("{\"if\":true,\"then\":false}", "null"))
                .isInstanceOf(AgentExecutionException.class);
    }

    @Test
    void uniquenessUsesJsonEqualityForNestedValuesAndKeepsOrderedArraysDistinct() {
        String schema = "{\"uniqueItems\":true}";
        validator.validateOutput(schema, "[1,\"1\",[1,2],[2,1],null]");
        validator.validateOutput("{\"uniqueItems\":false}", "[1,1]");
        assertThatThrownBy(() -> validator.validateOutput(schema, """
                [{"count":1,"items":[1.00,null]},{"items":[1,null],"count":1.0}]
                """)).isInstanceOf(AgentExecutionException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"allOf\":[]}", "{\"allOf\":{}}", "{\"allOf\":[{\"if\":0}]}",
            "{\"if\":{},\"then\":{\"minLength\":-1}}", "{\"else\":{\"maxItems\":1.5}}",
            "{\"uniqueItems\":\"true\"}", "{\"minItems\":2,\"maxItems\":1}",
            "{\"minLength\":3,\"maxLength\":1}", "{\"maxLength\":2147483648}"
    })
    void rejectsInvalidConditionsAndLimitsBeforePublication(String schema) {
        assertThatThrownBy(() -> validator.validateDefinition(schema))
                .isInstanceOf(AgentExecutionException.class);
    }

    @Test
    void enforcesExactlyOneCoherentBusinessOutcome() {
        String schema =
                """
                {"type":"object","required":["action","decision"],"oneOf":[
                 {"properties":{"action":{"const":"ANSWER"},"decision":{"enum":["READY","NOT_READY"]}}},
                 {"properties":{"action":{"const":"ABSTAIN"},"decision":{"const":"MISSING"}}}]}
                """;
        validator.validateDefinition(schema);
        validator.validateOutput(schema, "{\"action\":\"ABSTAIN\",\"decision\":\"MISSING\"}");
        validator.validateOutput(schema, "{\"action\":\"ANSWER\",\"decision\":\"READY\"}");
        assertThatThrownBy(
                        () ->
                                validator.validateOutput(
                                        schema, "{\"action\":\"ANSWER\",\"decision\":\"MISSING\"}"))
                .isInstanceOf(AgentExecutionException.class);
        assertThatThrownBy(() -> validator.validateOutput("{\"oneOf\":[{},{}]}", "{}"))
                .isInstanceOf(AgentExecutionException.class);
        assertThatThrownBy(() -> validator.validateDefinition("{\"oneOf\":[]}"))
                .isInstanceOf(AgentExecutionException.class);
    }
}
