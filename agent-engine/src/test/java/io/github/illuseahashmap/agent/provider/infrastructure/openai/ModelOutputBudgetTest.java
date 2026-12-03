package io.github.illuseahashmap.agent.provider.infrastructure.openai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderPort;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
                    ModelProviderPort adapter =
                            langchain
                                    ? new LangChain4jOpenAiModelProviderAdapter(
                                            json, new ProviderEndpointValidator(true), 8192)
                                    : new OpenAiCompatibleModelProviderAdapter(json);
                    var request =
                            new ModelProviderRequest(
                                            url,
                                            "test-only",
                                            "fixture",
                                            "system",
                                            "input",
                                            Duration.ofSeconds(5),
                                            "test")
                                    .withMaximumOutputTokens(1024)
                                    .withTimeout(Duration.ofSeconds(3));
                    assertThat(request.maximumOutputTokens()).isEqualTo(1024);
                    assertThat(adapter.capabilities(url).outputTokenLimit()).isTrue();
                    adapter.invoke(request);
                    var body = json.readTree(received.get());
                    assertThat(
                                    body.path(
                                                    responses
                                                            ? "max_output_tokens"
                                                            : langchain
                                                                    ? "max_tokens"
                                                                    : "max_completion_tokens")
                                            .asInt())
                            .isEqualTo(1024);
                } finally {
                    server.stop(0);
                }
            }
        }
    }
}
