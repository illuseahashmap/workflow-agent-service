package io.github.illuseahashmap.agent.provider.infrastructure.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderException;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderFailureKind;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderPort;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

class ModelOutputBudgetTest {
    @Test
    void adaptersTransmitOutputCapForBothProtocolsAndRetainItAcrossTimeoutCopy() throws Exception {
        var json = new ObjectMapper();
        for (boolean langchain : new boolean[] {false, true}) {
            for (boolean responses : new boolean[] {false, true}) {
                var received = new AtomicReference<String>();
                var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext(
                        "/",
                        exchange -> {
                            received.set(
                                    new String(
                                            exchange.getRequestBody().readAllBytes(),
                                            StandardCharsets.UTF_8));
                            String response =
                                    responses
                                            ? """
                                            {"id":"r1","model":"fixture","status":"completed",
                                             "output":[{"type":"message","role":"assistant",
                                             "content":[{"type":"output_text","text":"ok"}]}],
                                             "usage":{"input_tokens":1,"output_tokens":1,"total_tokens":2}}
                                            """
                                            : """
                                            {"id":"r1","model":"fixture","choices":[{"index":0,
                                             "finish_reason":"stop","message":{"role":"assistant","content":"ok"}}],
                                             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                                            """;
                            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                            exchange.getResponseHeaders().set("Content-Type", "application/json");
                            exchange.sendResponseHeaders(200, bytes.length);
                            exchange.getResponseBody().write(bytes);
                            exchange.close();
                        });
                server.start();
                try {
                    String url =
                            "http://127.0.0.1:"
                                    + server.getAddress().getPort()
                                    + "/v1/"
                                    + (responses ? "responses" : "chat/completions");
                    ModelProviderPort adapter = adapter(langchain, ProviderContextBudget.REQUEST_ONLY);
                    var original = new ModelProviderRequest(
                            url, "test-only", "fixture", "系统提示", "input\n工单", Duration.ofSeconds(5), "test");
                    var request = original.withMaximumOutputTokens(1024).withTimeout(Duration.ofSeconds(3));
                    assertThat(request.maximumOutputTokens()).isEqualTo(1024);
                    assertThat(adapter.capabilities(url).outputTokenLimit()).isTrue();
                    adapter.invoke(request);
                    String cap = responses ? "max_output_tokens" : langchain ? "max_tokens" : "max_completion_tokens";
                    String encoded = received.getAndSet(null);
                    assertThat(json.readTree(encoded).path(cap).asInt()).isEqualTo(1024);
                    int boundary = encoded.getBytes(StandardCharsets.UTF_8).length + 1024 + 256;
                    var fits = original.withContextBudget(boundary, 1024, 256).withTimeout(Duration.ofSeconds(3));
                    adapter.preflight(fits);
                    assertThat(received.get()).isNull();
                    adapter.invoke(fits);
                    assertThat(received.getAndSet(null)).isEqualTo(encoded);

                    var tooBig = fits.withContextBudget(boundary - 1, 1024, 256).withTimeout(Duration.ofSeconds(3));
                    assertDenied(adapter, tooBig);
                    assertThat(received.get()).isNull();

                    var global = adapter(langchain, new ProviderContextBudget(boundary - 1, 512, 256));
                    assertDenied(global, fits);
                    assertThat(received.get()).isNull();
                    global.preflight(original);
                    assertThat(received.get()).isNull();
                    global.invoke(original);
                    assertThat(json.readTree(received.getAndSet(null)).path(cap).asInt()).isEqualTo(512);

                    adapter.invoke(original);
                    assertThat(json.readTree(received.get()).has(cap)).isFalse();
                } finally {
                    server.stop(0);
                }
            }
        }
    }

    @Test
    void nativeToolsAndStructuredSchemaCountAgainstTheFirstRequest() {
        var tool = new ModelProviderRequest.ToolDefinition("lookup", "读".repeat(1024), "{\"type\":\"object\"}");
        var first = new ModelProviderRequest(
                "http://127.0.0.1:1/v1/chat/completions", "test-only", "fixture", "system", "hi",
                Duration.ofSeconds(2), "trace", List.of(tool), null);
        for (boolean langchain : new boolean[] {false, true}) {
            assertDenied(adapter(langchain, new ProviderContextBudget(2048, 256, 256)), first);
        }
        var structured = new ModelProviderRequest(
                first.baseUrl(), first.credential(), first.model(), first.systemPrompt(), first.userInput(),
                first.timeout(), first.traceId(), List.of(), null, new ModelProviderRequest.StructuredOutput(
                        "answer", "{\"type\":\"object\",\"description\":\"" + "x".repeat(2048) + "\"}"));
        assertDenied(adapter(true, ProviderContextBudget.REQUEST_ONLY), structured.withContextBudget(2048, 256, 256));
    }

    @Test
    void validatesReservesWithoutIntegerOverflowAndKeepsTheStricterWindow() {
        assertThatThrownBy(() -> new ProviderContextBudget(65536, Integer.MAX_VALUE, 2048))
                .isInstanceOf(IllegalArgumentException.class);
        var request = new ModelProviderRequest("url", "secret", "model", "prompt", "input", Duration.ofSeconds(1), "trace");
        assertThatThrownBy(() -> request.withContextBudget(65536, Integer.MAX_VALUE, 2048))
                .isInstanceOf(IllegalArgumentException.class);
        var policy = new ProviderContextBudget(65536, 4096, 2048);
        assertThat(policy.inputAllowance(request)).isEqualTo(59392);
        assertThat(policy.inputAllowance(request.withContextBudget(8192, 1024, 256))).isEqualTo(6912);
        assertThat(policy.inputAllowance(request.withContextBudget(131072, 1024, 256))).isEqualTo(62464);
    }

    private static ModelProviderPort adapter(boolean langchain, ProviderContextBudget budget) {
        var validator = new ProviderEndpointValidator(true);
        return langchain
                ? new LangChain4jOpenAiModelProviderAdapter(new ObjectMapper(), validator, 8192, budget)
                : new OpenAiCompatibleModelProviderAdapter(new ObjectMapper(), validator, 8192, budget);
    }

    private static void assertDenied(ModelProviderPort adapter, ModelProviderRequest request) {
        for (Runnable action : List.<Runnable>of(() -> adapter.preflight(request), () -> adapter.invoke(request))) {
            assertThatThrownBy(action::run).isInstanceOfSatisfying(ModelProviderException.class, failure -> {
                assertThat(failure.errorCode()).isEqualTo("PROVIDER_CONTEXT_LIMIT_EXCEEDED");
                assertThat(failure.failureKind()).isEqualTo(ModelProviderFailureKind.PERMANENT);
                assertThat(failure.safeDetail()).doesNotContain("test-only");
            });
        }
    }
}
