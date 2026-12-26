package io.github.illuseahashmap.agent.runtime.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.agent.runtime.domain.AgentFailure;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailureCategory;
import io.github.illuseahashmap.agent.runtime.domain.ResultStatus;

import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** Validates the small, portable JSON Schema subset supported by the first runtime. */
@Component
public class AgentOutputSchemaValidator {

    private final ObjectMapper objectMapper;

    public AgentOutputSchemaValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public void validateDefinition(String schema) {
        if (!StringUtils.hasText(schema)) {
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(schema);
            if (root == null || !root.isObject()) {
                throw invalid("Output Schema must be a JSON object");
            }
            validateSchemaNode(root);
        } catch (IOException exception) {
            throw invalid("Output Schema must be valid JSON");
        }
    }

    public void validateOutput(String schema, String content) {
        if (!StringUtils.hasText(schema)) {
            return;
        }
        try {
            JsonNode schemaNode = objectMapper.readTree(schema);
            JsonNode output =
                    objectMapper
                            .reader()
                            .with(
                                    com.fasterxml.jackson.databind.DeserializationFeature
                                            .FAIL_ON_TRAILING_TOKENS)
                            .readTree(content);
            if (!matches(schemaNode, output)) {
                throw invalidOutput("AGENT_OUTPUT_SCHEMA_INVALID");
            }
        } catch (IOException exception) {
            throw invalidOutput("AGENT_OUTPUT_NOT_JSON");
        }
    }

    public void validateInput(String schema, String content) {
        if (!StringUtils.hasText(schema)) {
            return;
        }
        try {
            JsonNode schemaNode = objectMapper.readTree(schema);
            JsonNode input =
                    objectMapper
                            .reader()
                            .with(
                                    com.fasterxml.jackson.databind.DeserializationFeature
                                            .FAIL_ON_TRAILING_TOKENS)
                            .readTree(content);
            if (!matches(schemaNode, input)) {
                throw new AgentExecutionException(
                        new AgentFailure(
                                "AGENT_INPUT_SCHEMA_INVALID",
                                AgentFailureCategory.INPUT_CONTRACT,
                                false,
                                ResultStatus.FAILED,
                                "Agent input did not satisfy the configured input contract"));
            }
        } catch (IOException exception) {
            throw new AgentExecutionException(
                    new AgentFailure(
                            "AGENT_INPUT_NOT_JSON",
                            AgentFailureCategory.INPUT_CONTRACT,
                            false,
                            ResultStatus.FAILED,
                            "Agent input must be valid JSON when an input schema is configured"),
                    exception);
        }
    }

    private void validateSchemaNode(JsonNode schema) {
        if (!schema.isObject()) {
            throw invalid("Schema node must be an object");
        }
        for (String keyword : List.of("oneOf", "allOf")) {
            JsonNode branches = schema.get(keyword);
            if (branches != null) {
                if (!branches.isArray() || branches.isEmpty() || branches.size() > 32) {
                    throw invalid("Schema " + keyword + " must contain 1 to 32 branches");
                }
                branches.forEach(this::validateSchemaNode);
            }
        }
        for (String keyword : List.of("if", "then", "else")) {
            JsonNode branch = schema.get(keyword);
            if (branch != null && !branch.isBoolean()) {
                validateSchemaNode(branch);
            }
        }
        validateBounds(schema, "minLength", "maxLength");
        validateBounds(schema, "minItems", "maxItems");
        if (schema.has("uniqueItems") && !schema.get("uniqueItems").isBoolean()) {
            throw invalid("Schema uniqueItems must be a boolean");
        }
        JsonNode choices = schema.get("enum");
        if (choices != null && (!choices.isArray() || choices.isEmpty())) {
            throw invalid("Schema enum must be a nonempty array");
        }
        JsonNode additional = schema.get("additionalProperties");
        if (additional != null && !additional.isBoolean()) {
            validateSchemaNode(additional);
        }
        JsonNode type = schema.get("type");
        if (type != null && !type.isTextual()) {
            throw invalid("Output Schema type must be a string");
        }
        JsonNode required = schema.get("required");
        if (required != null && !required.isArray()) {
            throw invalid("Output Schema required must be an array");
        }
        JsonNode properties = schema.get("properties");
        if (properties != null && !properties.isObject()) {
            throw invalid("Output Schema properties must be an object");
        }
        if (properties != null) {
            properties.fields().forEachRemaining(entry -> validateSchemaNode(entry.getValue()));
        }
        JsonNode items = schema.get("items");
        if (items != null) {
            if (!items.isObject()) {
                throw invalid("Schema items must be an object");
            }
            validateSchemaNode(items);
        }
    }

    private void validateBounds(JsonNode schema, String minimum, String maximum) {
        for (String keyword : List.of(minimum, maximum)) {
            JsonNode bound = schema.get(keyword);
            if (bound != null && (!bound.isIntegralNumber() || !bound.canConvertToInt() || bound.intValue() < 0)) {
                throw invalid("Schema " + keyword + " must be a nonnegative 32-bit integer");
            }
        }
        if (schema.path(minimum).asInt(0) > schema.path(maximum).asInt(Integer.MAX_VALUE)) {
            throw invalid("Schema " + minimum + " must not exceed " + maximum);
        }
    }

    private boolean matches(JsonNode schema, JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return false;
        }
        if (schema.isBoolean()) {
            return schema.booleanValue();
        }
        for (JsonNode constraint : schema.path("allOf")) {
            if (!matches(constraint, value)) {
                return false;
            }
        }
        if (schema.has("if")) {
            JsonNode branch = schema.get(matches(schema.get("if"), value) ? "then" : "else");
            if (branch != null && !matches(branch, value)) {
                return false;
            }
        }
        JsonNode alternatives = schema.get("oneOf");
        if (alternatives != null) {
            int matched = 0;
            for (var alternative : alternatives) {
                if (matches(alternative, value)) {
                    matched++;
                }
            }
            if (matched != 1) {
                return false;
            }
        }
        JsonNode choices = schema.get("enum");
        if (choices != null) {
            boolean found = false;
            Object key = equalityKey(value);
            for (JsonNode choice : choices) {
                if (key.equals(equalityKey(choice))) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        if (schema.has("const") && !equalityKey(schema.get("const")).equals(equalityKey(value))) {
            return false;
        }
        JsonNode additional = schema.get("additionalProperties");
        if (additional != null && value.isObject()) {
            var fields = value.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (!schema.path("properties").has(field.getKey())
                        && (additional.isBoolean()
                                ? !additional.booleanValue()
                                : !matches(additional, field.getValue()))) {
                    return false;
                }
            }
        }
        JsonNode type = schema.get("type");
        if (type != null && !matchesType(type.asText(), value)) {
            return false;
        }
        if (value.isTextual() && (schema.has("minLength") || schema.has("maxLength"))) {
            String text = value.textValue();
            int length = text.codePointCount(0, text.length());
            if (length < schema.path("minLength").asInt(0)
                    || length > schema.path("maxLength").asInt(Integer.MAX_VALUE)) {
                return false;
            }
        }
        JsonNode required = schema.get("required");
        if (required != null && value.isObject()) {
            for (JsonNode field : required) {
                if (!value.has(field.asText())) {
                    return false;
                }
            }
        }
        JsonNode properties = schema.get("properties");
        if (properties != null && value.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = properties.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (value.has(field.getKey())
                        && !matches(field.getValue(), value.get(field.getKey()))) {
                    return false;
                }
            }
        }
        if (value.isArray()) {
            if (value.size() < schema.path("minItems").asInt(0)
                    || value.size() > schema.path("maxItems").asInt(Integer.MAX_VALUE)) {
                return false;
            }
            JsonNode items = schema.get("items");
            var seen = schema.path("uniqueItems").asBoolean(false) ? new HashSet<>() : null;
            if (items != null || seen != null) {
                for (JsonNode item : value) {
                    if ((items != null && !matches(items, item))
                            || (seen != null && !seen.add(equalityKey(item)))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    // JSON equality ignores object field order and numeric representation, even in nested arrays.
    // Sharing this key keeps uniqueItems linear in the input size for ordinary hash distributions.
    private Object equalityKey(JsonNode value) {
        if (value.isNumber()) {
            return value.decimalValue().stripTrailingZeros();
        }
        if (value.isArray()) {
            var entries = new ArrayList<>(value.size());
            value.forEach(item -> entries.add(equalityKey(item)));
            return entries;
        }
        if (value.isObject()) {
            var fields = new HashMap<String, Object>();
            value.fields().forEachRemaining(field -> fields.put(field.getKey(), equalityKey(field.getValue())));
            return fields;
        }
        return value;
    }

    private boolean matchesType(String type, JsonNode value) {
        return switch (type) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isTextual();
            case "number" -> value.isNumber();
            case "integer" -> value.isIntegralNumber();
            case "boolean" -> value.isBoolean();
            case "null" -> value.isNull();
            default -> throw invalid("Unsupported Output Schema type: " + type);
        };
    }

    private AgentExecutionException invalid(String message) {
        return new AgentExecutionException(
                new AgentFailure(
                        "AGENT_OUTPUT_SCHEMA_INVALID",
                        AgentFailureCategory.OUTPUT_CONTRACT,
                        false,
                        ResultStatus.FAILED,
                        message));
    }

    private AgentExecutionException invalidOutput(String code) {
        return new AgentExecutionException(
                new AgentFailure(
                        code,
                        AgentFailureCategory.OUTPUT_CONTRACT,
                        false,
                        ResultStatus.FAILED,
                        "Agent output did not satisfy the configured result policy"));
    }
}
