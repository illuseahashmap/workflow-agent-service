package io.github.illuseahashmap.workflow.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.agent.runtime.application.AgentRunWorkerService;
import io.github.illuseahashmap.workflow.WorkflowAgentServiceApplication;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * Real TCP, authentication, CSRF, controllers, persistence and worker; deterministic model only.
 */
@SpringBootTest(
        classes = WorkflowAgentServiceApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SupportRagDemoHttpIntegrationTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:17-alpine");

    @org.springframework.beans.factory.annotation.Value("${local.server.port}")
    private int port;

    @Autowired private AgentRunWorkerService worker;
    @Autowired private org.flowable.engine.TaskService tasks;

    @Autowired
    private io.github.illuseahashmap.knowledge.ingestion.application.IngestionWorker ingestion;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private io.github.illuseahashmap.agent.provider.infrastructure.mock.MockModelProviderAdapter
            model;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private io.github.illuseahashmap.workflow.agent.KnowledgeSearchAgentTool search;

    private static final java.nio.file.Path PACK =
            java.nio.file.Path.of("../docs/fixtures/demos/support-escalation-v1");
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http =
            HttpClient.newBuilder()
                    .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.flyway.baseline-on-migrate", () -> "false");
        r.add("spring.flyway.baseline-version", () -> "0");
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("flowable.database-schema-update", () -> "true");
        r.add("flowable.async-executor-activate", () -> "false");
        r.add("workflow.security.enabled", () -> "false");
        r.add("workflow.runtime.environment", () -> "test");
        r.add(
                "workflow.auth.token.secret",
                () -> "isolated-business-http-token-secret-over-32-bytes");
        r.add("workflow.auth.token.cookie-secure", () -> "false");
        r.add("workflow.auth.bootstrap-admin.enabled", () -> "true");
        r.add("workflow.auth.bootstrap-admin.username", () -> "http-admin");
        r.add("workflow.auth.bootstrap-admin.password", () -> "isolated-http-test-password");
        r.add("workflow.agent.worker.enabled", () -> "false");
        r.add("workflow.knowledge.ingestion.enabled", () -> "true");
        r.add("workflow.knowledge.retrieval.enabled", () -> "true");
        r.add("workflow.agent.graph.enabled", () -> "true");
        r.add("workflow.agent.graph.allow-loopback-http", () -> "true");
        r.add("workflow.agent.graph.worker-token", () -> "x".repeat(40));
        r.add("workflow.agent.graph.artifact-digest", () -> "b".repeat(64));
        r.add(
                "workflow.agent.credentials.master-key-base64",
                () -> java.util.Base64.getEncoder().encodeToString(new byte[32]));
    }

    @Test
    void deployAndRunSupportCasesWithRealRagAndFixedHumanOwners() throws Exception {
        send(
                "POST",
                "/auth/login",
                Map.of("username", "http-admin", "password", "isolated-http-test-password"),
                get("/auth/csrf").asText(),
                200);
        var principal = get("/auth/me").path("userId").asText();
        var manifest = json.readTree(java.nio.file.Files.readString(PACK.resolve("manifest.json")));
        String source = manifest.path("sourceCode").asText();
        for (var file : manifest.path("documents")) {
            String content =
                    java.nio.file.Files.readString(PACK.resolve(file.asText()))
                            .replace("\r\n", "\n");
            write(
                    "POST",
                    "/knowledge/documents",
                    Map.of(
                            "sourceCode",
                            source,
                            "sourceName",
                            "Support demo",
                            "externalDocumentId",
                            file.asText(),
                            "version",
                            1,
                            "contentHash",
                            java.util.HexFormat.of()
                                    .formatHex(
                                            java.security.MessageDigest.getInstance("SHA-256")
                                                    .digest(
                                                            content.getBytes(
                                                                    java.nio.charset
                                                                            .StandardCharsets
                                                                            .UTF_8))),
                            "content",
                            content));
        }
        for (int i = 0; i < 4; i++) {
            var now = java.time.Instant.now();
            ingestion.runOnce("default", now, now.plusSeconds(60));
        }
        var indexes = get("/knowledge/index-versions");
        long index = 0;
        for (var row : indexes) {
            if (row.path("sourceCode").asText().equals(source)) {
                index = Math.max(index, row.path("id").asLong());
            }
        }
        assertThat(index).isPositive();
        write(
                "POST",
                "/knowledge/scope-grants",
                Map.of("principalId", principal, "scopeCode", source));
        long profile =
                write(
                                "POST",
                                "/knowledge/retrieval-profiles",
                                Map.of(
                                        "profileCode",
                                        "support-demo",
                                        "strategy",
                                        "KEYWORD",
                                        "maxResults",
                                        10,
                                        "minimumScore",
                                        0,
                                        "indexVersionId",
                                        index,
                                        "knowledgeScopes",
                                        java.util.List.of(source)))
                        .path("id")
                        .asLong();
        write("POST", "/knowledge/retrieval-profiles/" + profile + "/publish", Map.of());
        long provider =
                write(
                                "POST",
                                "/agent-providers",
                                Map.of(
                                        "code",
                                        "support-mock",
                                        "name",
                                        "deterministic test only",
                                        "type",
                                        "MOCK",
                                        "defaultModel",
                                        "mock",
                                        "enabled",
                                        true))
                        .path("id")
                        .asLong();
        long definition =
                write(
                                "POST",
                                "/agents",
                                Map.of(
                                        "code",
                                        manifest.path("code").asText(),
                                        "name",
                                        manifest.path("name").asText(),
                                        "description",
                                        "synthetic demo",
                                        "enabled",
                                        true))
                        .path("id")
                        .asLong();
        long version = get("/agents/" + definition + "/versions").get(0).path("id").asLong();
        write("PUT", "/agents/versions/" + version + "/runtime", manifest.path("runtime"));
        var settings = new java.util.LinkedHashMap<String, Object>();
        settings.put("executionMode", "PLATFORM_AGENT");
        settings.put("providerId", provider);
        settings.put("modelName", "mock");
        settings.put(
                "systemPrompt", java.nio.file.Files.readString(PACK.resolve("system-prompt.txt")));
        settings.put("timeoutSeconds", 120);
        settings.put("failurePolicy", "MANUAL_REVIEW");
        settings.put(
                "inputSchema", java.nio.file.Files.readString(PACK.resolve("input.schema.json")));
        settings.put(
                "outputSchema", java.nio.file.Files.readString(PACK.resolve("output.schema.json")));
        settings.put("toolCodes", java.util.List.of("knowledge_search"));
        settings.put("retrievalProfileVersionId", profile);
        assertSeparateToolPolicy(definition, version, settings);
        write("POST", "/agents/" + definition + "/versions/" + version, settings);
        write("POST", "/agents/" + definition + "/versions/" + version + "/publish", Map.of());
        assertGraphPolicyPublication(definition, settings);
        String bpmn =
                java.nio.file.Files.readString(PACK.resolve("process.bpmn20.xml"))
                        .replace("__AGENT_VERSION_ID__", Long.toString(version))
                        .replace("__FIRST_LINE_OWNER__", "http-admin")
                        .replace("__SECOND_LINE_OWNER__", "http-admin")
                        .replace("__SERVICE_OWNER__", "http-admin");
        var deployed =
                write(
                        "POST",
                        "/workflow/management/process/deploy",
                        Map.of(
                                "processDefinitionKey",
                                manifest.path("code").asText(),
                                "processDefinitionName",
                                manifest.path("name").asText(),
                                "bpmnXml",
                                bpmn));
        write(
                "POST",
                "/workflow/management/process/definition/activate",
                Map.of(
                        "processDefinitionKey",
                        manifest.path("code").asText(),
                        "version",
                        deployed.path("version").asInt()));
        var receipt = new java.util.concurrent.atomic.AtomicReference<String>();
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            var result =
                                    (io.github.illuseahashmap.agent.runtime.application.port
                                                    .AgentTool.Result)
                                            invocation.callRealMethod();
                            receipt.set(result.output());
                            return result;
                        })
                .when(search)
                .execute(org.mockito.ArgumentMatchers.any());
        for (var sample :
                json.readTree(java.nio.file.Files.readString(PACK.resolve("cases.json")))) {
            receipt.set(null);
            var count = new java.util.concurrent.atomic.AtomicInteger();
            org.mockito.Mockito.doAnswer(
                            invocation -> {
                                String output;
                                switch (count.getAndIncrement()) {
                                    case 0 ->
                                            output =
                                                    "{\"schemaVersion\":\"1\",\"mode\":\"RAG\",\"reason\":\"Read"
                                                        + " support"
                                                        + " policy\",\"requestedTools\":[\"knowledge_search\"],\"steps\":[\"retrieve\",\"summarize\"]}";
                                    case 1 ->
                                            output =
                                                    "{\"action\":\"TOOL_CALL\",\"tool\":\"knowledge_search\",\"arguments\":{\"query\":\"升级二线材料"
                                                        + " 客户沟通责任 客户服务范围\"}}";
                                    default -> {
                                        assertThat(receipt.get()).isNotNull();
                                        var result = json.readTree(receipt.get());
                                        assertThat(result.path("status").asText())
                                                .isEqualTo("SUCCESS");
                                        assertThat(result.path("evidence").toString())
                                                .contains("升级");
                                        output =
                                                json.writeValueAsString(
                                                        Map.of(
                                                                "decision",
                                                                sample.path("expectedDecision")
                                                                        .asText(),
                                                                "summary",
                                                                "依据演示升级规范整理材料；不承诺免费服务。",
                                                                "missingItems",
                                                                sample.path("caseId")
                                                                                .asText()
                                                                                .equals("missing")
                                                                        ? java.util.List.of(
                                                                                "发生时间", "排查记录",
                                                                                "通知状态")
                                                                        : java.util.List.of(),
                                                                "citations",
                                                                java.util.List.of(
                                                                        result.path("citations")
                                                                                .get(0)
                                                                                .path("citationId")
                                                                                .asText()),
                                                                "customerCommunication",
                                                                "一线继续更新客户，改派不等于通知。"));
                                    }
                                }
                                return new io.github.illuseahashmap.agent.provider.application.port
                                        .ModelProviderResponse(
                                        output, "mock", "demo-test", "stop", 0, 0, 0, 0);
                            })
                    .when(model)
                    .invoke(org.mockito.ArgumentMatchers.any());
            var started =
                    write(
                            "POST",
                            "/workflow/process/start",
                            Map.of(
                                    "processDefinitionKey",
                                    manifest.path("code").asText(),
                                    "businessKey",
                                    "support-" + sample.path("caseId").asText(),
                                    "variables",
                                    Map.of("ticket", sample.path("ticket"))));
            assertThat(worker.executeNext()).isTrue();
            String instance = started.path("processInstanceId").asText();
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(15))
                    .until(() -> tasks.createTaskQuery().processInstanceId(instance).count() == 1);
            var task = tasks.createTaskQuery().processInstanceId(instance).singleResult();
            assertThat(task).as(started.toString()).isNotNull();
            assertThat(task.getTaskDefinitionKey()).isEqualTo(sample.path("expectedTask").asText());
            assertThat(task.getAssignee()).isEqualTo("http-admin");
            assertThat(receipt.get()).isNotNull();
            tasks.complete(task.getId());
        }
        org.mockito.Mockito.doReturn(
                        new io.github.illuseahashmap.agent.provider.application.port
                                .ModelProviderResponse(
                                "{\"resultStatus\":\"NEED_INFORMATION\"}",
                                "diagnostic-model",
                                "diagnostic-request",
                                "stop",
                                123,
                                45,
                                6,
                                250))
                .when(model)
                .invoke(org.mockito.ArgumentMatchers.any());
        var malformedTicket =
                json.readTree(java.nio.file.Files.readString(PACK.resolve("cases.json")))
                        .get(1)
                        .path("ticket");
        var malformed =
                write(
                        "POST",
                        "/workflow/process/start",
                        Map.of(
                                "processDefinitionKey",
                                manifest.path("code").asText(),
                                "businessKey",
                                "support-invalid-status",
                                "variables",
                                Map.of("ticket", malformedTicket)));
        assertThat(worker.executeNext()).isTrue();
        String malformedInstance = malformed.path("processInstanceId").asText();
        org.awaitility.Awaitility.await()
                .atMost(Duration.ofSeconds(15))
                .until(
                        () ->
                                tasks.createTaskQuery().processInstanceId(malformedInstance).count()
                                        == 1);
        var malformedRun =
                get("/agent-runs/process-instances/" + malformedInstance)
                        .get(0)
                        .path("id")
                        .asLong();
        var detail = get("/agent-runs/" + malformedRun);
        assertThat(detail.path("run").path("errorCode").asText())
                .isEqualTo("AGENT_RESULT_STATUS_INVALID");
        assertThat(detail.path("payload").path("outputSnapshotJson").isNull()).isTrue();
        assertThat(detail.path("modelInvocations").get(0).path("inputTokens").asInt())
                .isEqualTo(123);
        assertThat(detail.path("modelInvocations").get(0).path("providerRequestId").asText())
                .isEqualTo("diagnostic-request");
        assertThat(detail.path("checkpoints").toString())
                .contains("MODEL_REJECTED_DIAGNOSTIC", "NEED_INFORMATION");
        assertThat(detail.path("recoveryDecisions").get(0).path("failureCategory").asText())
                .isEqualTo("OUTPUT_CONTRACT");
        send(
                "POST",
                "/agent-runs/" + malformedRun + "/retry",
                Map.of(
                        "reason",
                        "must not retry after workflow handoff",
                        "retryWindowSeconds",
                        120),
                get("/auth/csrf").asText(),
                409);
        send(
                "DELETE",
                "/knowledge/scope-grants?principalId=" + principal + "&scopeCode=" + source,
                null,
                get("/auth/csrf").asText(),
                200);
        receipt.set(null);
        var phase = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(
                        invocation ->
                                new io.github.illuseahashmap.agent.provider.application.port
                                        .ModelProviderResponse(
                                        phase.getAndIncrement() == 0
                                                ? "{\"schemaVersion\":\"1\",\"mode\":\"RAG\",\"reason\":\"Read"
                                                      + " policy\",\"requestedTools\":[\"knowledge_search\"],\"steps\":[\"retrieve\"]}"
                                                : "{\"action\":\"TOOL_CALL\",\"tool\":\"knowledge_search\",\"arguments\":{\"query\":\"升级二线材料\"}}",
                                        "mock",
                                        "revoked-test",
                                        "stop",
                                        0,
                                        0,
                                        0,
                                        0))
                .when(model)
                .invoke(org.mockito.ArgumentMatchers.any());
        var first =
                json.readTree(java.nio.file.Files.readString(PACK.resolve("cases.json"))).get(0);
        var revoked =
                write(
                        "POST",
                        "/workflow/process/start",
                        Map.of(
                                "processDefinitionKey",
                                manifest.path("code").asText(),
                                "businessKey",
                                "support-revoked",
                                "variables",
                                Map.of("ticket", first.path("ticket"))));
        assertThat(worker.executeNext()).isTrue();
        String revokedInstance = revoked.path("processInstanceId").asText();
        org.awaitility.Awaitility.await()
                .atMost(Duration.ofSeconds(15))
                .until(
                        () ->
                                tasks.createTaskQuery().processInstanceId(revokedInstance).count()
                                        == 1);
        assertThat(
                        tasks.createTaskQuery()
                                .processInstanceId(revokedInstance)
                                .singleResult()
                                .getTaskDefinitionKey())
                .isEqualTo("SERVICE_REVIEW");
        assertThat(receipt.get()).isNull();
    }

    /** Full distribution check. Uses only the Testcontainer and a MOCK provider. */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
            named = "WORKFLOW_DELEGATION_HTTP_PROBE", matches = "1")
    void exerciseRemoteDelegationInstallerThroughRealWorkerAndSpringHost() throws Exception {
        send("POST", "/auth/login",
                Map.of("username", "http-admin", "password", "isolated-http-test-password"),
                get("/auth/csrf").asText(), 200);
        String tenant = get("/auth/me").path("tenantCode").asText();
        long provider = write("POST", "/agent-providers", Map.of(
                "code", "delegation-smoke", "name", "Offline installer provider",
                "type", "MOCK", "defaultModel", "mock", "enabled", true)).path("id").asLong();
        var sql = new org.springframework.jdbc.core.JdbcTemplate(
                new org.springframework.jdbc.datasource.DriverManagerDataSource(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        sql.execute("CREATE DATABASE delegation_checkpoints");
        sql.update("INSERT INTO agent_graph_call_resource VALUES('account:mock',1)");
        sql.update("INSERT INTO agent_graph_resource_binding VALUES(?,'PROVIDER',?,'account:mock')",
                tenant, Long.toString(provider));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(invocation -> {
            int turn = calls.incrementAndGet();
            String output = turn == 1 ? """
                    {"action":"TOOL_CALL","tool":"delegate_agent","arguments":{"expert":"service_area"}}
                    """ : """
                    {"decision":"MANUAL_REVIEW","reviewCode":"AREA-R7"}
                    """;
            return new io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse(
                    output, "mock", "mock-" + turn, "stop", 12, 10, 0, 1);
        }).when(model).invoke(org.mockito.ArgumentMatchers.any());
        var log = java.nio.file.Files.createTempFile("delegation-http-", ".log");
        var command = new ProcessBuilder("uv", "run", "--frozen", "python", "tests/delegation_host_probe.py")
                .directory(java.nio.file.Path.of("../agent-runtime-langgraph").toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        var env = command.environment();
        env.put("DELEGATION_URL", "http://127.0.0.1:" + port);
        env.put("DELEGATION_PROVIDER", Long.toString(provider));
        env.put("DELEGATION_PASSWORD", "isolated-http-test-password");
        env.put("DELEGATION_DSN", "postgresql://" + POSTGRES.getUsername() + ":" + POSTGRES.getPassword()
                + "@" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/delegation_checkpoints");
        var process = command.start();
        try {
            assertThat(process.waitFor(130, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).withFailMessage(java.nio.file.Files.readString(log)).isZero();
            assertThat(calls).hasValue(3);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            java.nio.file.Files.deleteIfExists(log);
        }
    }

    @Test
    void publishOnlyEligibleSpecialistsOnACompatibleGraphParent() throws Exception {
        send("POST", "/auth/login",
                Map.of("username", "http-admin", "password", "isolated-http-test-password"),
                get("/auth/csrf").asText(), 200);
        var provider = write("POST", "/agent-providers", Map.of(
                "code", "delegation-mock", "name", "Delegation test provider",
                "type", "MOCK", "defaultModel", "mock", "enabled", true)).path("id").asLong();
        var settings = new java.util.LinkedHashMap<String, Object>();
        settings.put("executionMode", "PLATFORM_AGENT");
        settings.put("providerId", provider);
        settings.put("modelName", "mock");
        settings.put("systemPrompt", "Return a structured support opinion.");
        settings.put("timeoutSeconds", 120);
        settings.put("failurePolicy", "MANUAL_REVIEW");
        settings.put("inputSchema", """
                {"type":"object","properties":{"topic":{"type":"string"}},"required":["topic"]}
                """);
        settings.put("outputSchema", """
                {"type":"object","properties":{"opinion":{"type":"string"}},"required":["opinion"]}
                """);
        settings.put("toolCodes", java.util.List.of());
        var expert = draft("support-specialist");
        var nativeExpert = draft("support-native");
        var outOfScope = draft("support-wide-scope");
        var parent = draft("support-supervisor");
        write("POST", expert.path(), settings);
        useGraph(expert);
        write("POST", expert.path() + "/publish", Map.of());
        write("POST", nativeExpert.path(), settings);
        write("POST", nativeExpert.path() + "/publish", Map.of());
        settings.put("toolCodes", java.util.List.of("agent_run_status"));
        write("POST", outOfScope.path(), settings);
        useGraph(outOfScope);
        write("POST", outOfScope.path() + "/publish", Map.of());

        settings.put("toolCodes", java.util.List.of("delegate_agent"));
        // Parent still uses the native runtime. It must reject the delegation policy.
        rejectDelegation(parent, settings, expert.version());
        useGraph(parent);
        rejectDelegation(parent, settings, nativeExpert.version());
        rejectDelegation(parent, settings, outOfScope.version());
        rejectDelegation(parent, settings, parent.version());
        var incompatible = new java.util.LinkedHashMap<>(settings);
        incompatible.put("inputSchema", "{\"type\":\"object\"}");
        rejectDelegation(parent, incompatible, expert.version());
        incompatible = new java.util.LinkedHashMap<>(settings);
        incompatible.put("modelName", "different-model");
        rejectDelegation(parent, incompatible, expert.version());
        // Both versions independently validate. Cross-version binding is enforced at publication.
        incompatible = new java.util.LinkedHashMap<>(settings);
        incompatible.put("outputSchema", """
                {"type":"object","properties":{"opinion":{"type":"boolean"}},"required":["opinion"]}
                """);
        rejectDelegation(parent, incompatible, expert.version(), "opinion");
        incompatible.put("outputSchema", """
                {"type":"object","properties":{"area":{"type":"string"}},"required":["area"]}
                """);
        rejectDelegation(parent, incompatible, expert.version(), "area");

        write("POST", "/agents/" + expert.definition(), definition(expert.code(), false));
        rejectDelegation(parent, settings, expert.version());
        write("POST", "/agents/" + expert.definition(), definition(expert.code(), true));
        // Reuse the rejected draft, now with the exact same expert enabled.
        var published = write("POST", parent.path() + "/publish", Map.of());
        assertThat(published.path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(published.at("/toolPolicy/delegation/experts/0/version_id").asLong())
                .isEqualTo(expert.version());
    }

    private record Draft(String code, long definition, long version) {
        String path() {
            return "/agents/" + definition + "/versions/" + version;
        }
    }

    private Map<String, Object> definition(String code, boolean enabled) {
        return Map.of("code", code, "name", code, "description", "Delegation fixture", "enabled", enabled);
    }

    private Draft draft(String code) throws Exception {
        long definition = write("POST", "/agents", definition(code, true)).path("id").asLong();
        long version = get("/agents/" + definition + "/versions").get(0).path("id").asLong();
        return new Draft(code, definition, version);
    }

    private void useGraph(Draft draft) throws Exception {
        write("PUT", "/agents/versions/" + draft.version() + "/runtime",
                Map.of("backend", "LANGGRAPH", "stateSchemaVersion", 2,
                        "artifactDigest", "b".repeat(64), "maxModelCalls", 8, "maxToolCalls", 4));
    }

    private void rejectDelegation(Draft parent, Map<String, Object> settings, long child) throws Exception {
        rejectDelegation(parent, settings, child, null);
    }

    private void rejectDelegation(Draft parent, Map<String, Object> settings, long child,
            String resultField) throws Exception {
        var configured = new java.util.LinkedHashMap<>(settings);
        var delegation = new java.util.LinkedHashMap<String, Object>();
        delegation.put("max_children", 1);
        delegation.put("timeout_seconds", 60);
        delegation.put("reserve_seconds", 15);
        delegation.put("experts", java.util.List.of(Map.of(
                "alias", "support", "version_id", child, "description", "Support specialist")));
        if (resultField != null) {
            delegation.put("result_fields", java.util.List.of(resultField));
        }
        configured.put("toolPolicy", Map.of(
                "version", 2, "required_first", "",
                "required_tools", java.util.List.of("delegate_agent"),
                "common_tools", java.util.List.of("delegate_agent"),
                "selector", "", "groups", Map.of(), "missing_guards", java.util.List.of(),
                "delegation", delegation));
        write("POST", parent.path(), configured);
        send("POST", parent.path() + "/publish", Map.of(), get("/auth/csrf").asText(), 400);
    }

    private void assertGraphPolicyPublication(long definition, Map<String, Object> settings)
            throws Exception {
        String versions = "/agents/" + definition + "/versions";
        long version = write("POST", versions, Map.of()).path("id").asLong();
        String draft = versions + "/" + version;
        var policy = json.readTree(java.nio.file.Files.readString(PACK.resolve("tool-policy-v2.json")));
        var configured = new java.util.LinkedHashMap<>(settings);
        configured.put("toolPolicy", policy);
        write("POST", draft, configured);
        var runtime = new java.util.LinkedHashMap<String, Object>();
        runtime.put("backend", "LANGGRAPH");
        runtime.put("stateSchemaVersion", 2);
        runtime.put("artifactDigest", "b".repeat(64));
        runtime.put("maxModelCalls", 1);
        runtime.put("maxToolCalls", 4);
        String binding = "/agents/versions/" + version + "/runtime";
        write("PUT", binding, runtime);
        send("POST", draft + "/publish", Map.of(), get("/auth/csrf").asText(), 400);
        runtime.put("maxModelCalls", 8);
        write("PUT", binding, runtime);
        var published = write("POST", draft + "/publish", Map.of());
        assertThat(published.path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(published.path("toolPolicy")).isEqualTo(policy);
        var next = write("POST", versions, Map.of());
        assertThat(next.path("status").asText()).isEqualTo("DRAFT");
        assertThat(next.path("toolPolicy")).isEqualTo(policy);
    }

    private void assertSeparateToolPolicy(long definition, long version, Map<String, Object> settings)
            throws Exception {
        String versions = "/agents/" + definition + "/versions";
        String draft = versions + "/" + version;
        var policy = json.readTree(java.nio.file.Files.readString(PACK.resolve("tool-policy-v2.json")));
        var configured = new java.util.LinkedHashMap<>(settings);
        configured.put("toolPolicy", policy);
        var saved = write("POST", draft, configured);
        assertThat(saved.path("toolPolicy")).isEqualTo(policy);
        assertThat(saved.path("outputSchema").asText()).doesNotContain("x-graph-tool-policy");
        assertThat(get(versions).get(0).path("toolPolicy")).isEqualTo(policy);
        // A legacy update cannot silently erase the policy. Native publication must fail closed.
        assertThat(write("POST", draft, settings).path("toolPolicy")).isEqualTo(policy);
        send("POST", draft + "/publish", Map.of(), get("/auth/csrf").asText(), 400);
        var clear = new java.util.LinkedHashMap<>(settings);
        clear.put("clearToolPolicy", true);
        clear.put("toolPolicy", null);
        assertThat(write("POST", draft, clear).hasNonNull("toolPolicy")).isFalse();
        var legacy = new java.util.LinkedHashMap<>(settings);
        var legacyOutput = (com.fasterxml.jackson.databind.node.ObjectNode)
                json.readTree((String) settings.get("outputSchema"));
        var oldPolicy = json.readTree(java.nio.file.Files.readString(PACK.resolve("tool-policy.json")));
        legacyOutput.set("x-graph-tool-policy", oldPolicy);
        legacy.put("outputSchema", legacyOutput.toString());
        write("POST", draft, legacy);
        assertThat(write("POST", draft, settings).path("toolPolicy")).isEqualTo(oldPolicy);
        legacy.put("toolPolicy", policy);
        send("POST", draft, legacy, get("/auth/csrf").asText(), 400);
        assertThat(write("POST", draft, clear).hasNonNull("toolPolicy")).isFalse();
    }

    private JsonNode get(String path) throws Exception {
        return send("GET", path, null, null, 200);
    }

    private JsonNode write(String method, String path, Object value) throws Exception {
        return send(method, path, value, get("/auth/csrf").asText(), 200);
    }

    private JsonNode send(String method, String path, Object value, String csrf, int expected)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(20))
                        .header("Content-Type", "application/json");
        if (csrf != null) {
            request.header("X-XSRF-TOKEN", csrf);
        }
        request.method(
                method,
                value == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(value)));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as(method + " " + path + ": " + response.body())
                .isEqualTo(expected);
        return json.readTree(response.body()).path("data");
    }
}
