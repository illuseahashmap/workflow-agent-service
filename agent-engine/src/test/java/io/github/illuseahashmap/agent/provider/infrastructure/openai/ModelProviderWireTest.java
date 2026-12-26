package io.github.illuseahashmap.agent.provider.infrastructure.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderException;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderPort;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderWire;
import io.github.illuseahashmap.workflow.shared.context.ExecutionDeadline;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ModelProviderWireTest {
    private static final String CHAT = """
            {"id":"response-id","object":"chat.completion","model":"model","created":1,
             "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":7,"completion_tokens":2,"total_tokens":9}}
            """;
    private static final String RESPONSES = """
            {"id":"response-id","model":"model","status":"completed",
             "output":[{"type":"message","role":"assistant","content":[
                {"type":"output_text","text":"ok","annotations":[]}]}],
             "usage":{"input_tokens":7,"output_tokens":2,"total_tokens":9}}
            """;

    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<byte[]> body = new AtomicReference<>();
    private final AtomicReference<List<String>> ids = new AtomicReference<>();
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private ModelProviderRequest start(boolean responses, int status, String reply) throws Exception {
        String path = responses ? "/v1/responses" : "/v1/chat/completions";
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                ids.set(exchange.getRequestHeaders().get("X-Client-Request-Id"));
                body.set(exchange.getRequestBody().readAllBytes());
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        return new ModelProviderRequest(
                "http://127.0.0.1:" + server.getAddress().getPort() + path,
                "synthetic-secret", "model", "system", "区域例外\n\"user\"",
                Duration.ofSeconds(5), "untrusted-trace");
    }

    private ModelProviderPort.Http adapter(boolean framework) {
        var policy = new ProviderEndpointValidator(true);
        return framework
                ? new LangChain4jOpenAiModelProviderAdapter(new ObjectMapper(), policy, 8192)
                : new OpenAiCompatibleModelProviderAdapter(new ObjectMapper(), policy, 8192);
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void bindsExactlyTheCapturedBodyOnceAndNeverUsesTraceOrResponseId(boolean framework, boolean responses)
            throws Exception {
        var request = start(responses, 200, responses ? RESPONSES : CHAT);
        var adapter = adapter(framework);
        var requestId = UUID.randomUUID();
        var digest = new AtomicReference<String>();
        var wire = new ModelProviderWire(hash -> {
            assertThat(calls.get()).isZero();
            assertThat(digest.compareAndSet(null, hash)).isTrue();
            return requestId;
        });
        adapter.preflight(request);
        assertThat(wire.bound()).isFalse();
        assertThat(calls.get()).isZero();
        assertThat(adapter.invokeBound(request, wire).content()).isEqualTo("ok");
        assertThat(ids.get()).containsExactly(requestId.toString());
        assertThat(digest.get()).isEqualTo(HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(body.get())));
        assertThat(wire.usage()).isEqualTo(new ModelProviderWire.Usage(7, 2));
        assertThatThrownBy(() -> adapter.invokeBound(request, wire)).isInstanceOf(RuntimeException.class);
        assertThat(calls.get()).isOne();
        assertThat(adapter.invoke(request).content()).isEqualTo("ok");
        assertThat(ids.get()).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void registrationFailureAndExpiredDeadlinePreventAnySend(boolean framework) throws Exception {
        var request = start(false, 200, CHAT);
        var adapter = adapter(framework);
        var refused = new ModelProviderWire(hash -> {
            throw new IllegalStateException("stale lease");
        });
        assertThatThrownBy(() -> adapter.invokeBound(request, refused)).isInstanceOf(RuntimeException.class);
        assertThat(refused.bound()).isFalse();

        var clock = new AtomicLong();
        var late = new ModelProviderWire(hash -> {
            clock.set(Duration.ofSeconds(6).toNanos());
            return UUID.randomUUID();
        });
        try (var ignored = ExecutionDeadline.open(Duration.ofSeconds(5), clock::get)) {
            assertThatThrownBy(() -> adapter.invokeBound(request, late)).isInstanceOf(RuntimeException.class);
            assertThat(late.bound()).isTrue();
        }
        assertThat(calls.get()).isZero();
    }

    @Test
    void structuredSchemaRejectionCannotStartASecondRequest() throws Exception {
        var base = start(false, 400, """
                {"error":{"message":"response_format json_schema is unsupported","type":"invalid_request_error"}}
                """);
        var request = new ModelProviderRequest(base.baseUrl(), base.credential(), base.model(), base.systemPrompt(),
                base.userInput(), base.timeout(), base.traceId(), List.of(), null,
                new ModelProviderRequest.StructuredOutput("agent_result", """
                        {"type":"object","properties":{"summary":{"type":"string"}},
                         "required":["summary"],"additionalProperties":false}
                        """));
        var wire = new ModelProviderWire(hash -> UUID.randomUUID());
        assertThatThrownBy(() -> adapter(true).invokeBound(request, wire))
                .isInstanceOfSatisfying(ModelProviderException.class,
                        exception -> assertThat(exception.confirmedRejection()).isTrue());
        assertThat(calls.get()).isOne();
        assertThat(wire.usage()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "\"0\"", "1.0", "-1", "2147483648"})
    void missingOrCoercedCountsAreNotProofOfUsage(String count) throws Exception {
        var request = start(false, 200, CHAT.replace("\"prompt_tokens\":7", "\"prompt_tokens\":" + count));
        var wire = new ModelProviderWire(hash -> UUID.randomUUID());
        assertThat(adapter(false).invokeBound(request, wire).content()).isEqualTo("ok");
        assertThat(wire.usage()).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void usageIsCapturedBeforeAnUnusableReplyIsRejected(boolean framework) throws Exception {
        var request = start(false, 200, """
                {"id":"invalid-response","model":"model","choices":[],
                 "usage":{"prompt_tokens":19,"completion_tokens":8,"total_tokens":27}}
                """);
        var wire = new ModelProviderWire(hash -> UUID.randomUUID());
        assertThatThrownBy(() -> adapter(framework).invokeBound(request, wire))
                .isInstanceOf(ModelProviderException.class);
        assertThat(wire.usage()).isEqualTo(new ModelProviderWire.Usage(19, 8));
        assertThat(calls.get()).isOne();
    }

    @Test
    void aPairOfExplicitZeroCountsIsKnownUsage() throws Exception {
        var request = start(false, 200, CHAT.replace("\"prompt_tokens\":7", "\"prompt_tokens\":0")
                .replace("\"completion_tokens\":2", "\"completion_tokens\":0").replace("\"total_tokens\":9", "\"total_tokens\":0"));
        var wire = new ModelProviderWire(hash -> UUID.randomUUID());
        assertThat(adapter(false).invokeBound(request, wire).content()).isEqualTo("ok");
        assertThat(wire.usage()).isEqualTo(new ModelProviderWire.Usage(0, 0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void legacyDefaultZeroOnPartialUsageDoesNotCreateACostFact(boolean framework) throws Exception {
        var request = start(false, 200, CHAT.replace("\"completion_tokens\":2,", ""));
        var wire = new ModelProviderWire(hash -> UUID.randomUUID());
        assertThat(adapter(framework).invokeBound(request, wire).content()).isEqualTo("ok");
        assertThat(wire.usage()).isNull();
    }
}
