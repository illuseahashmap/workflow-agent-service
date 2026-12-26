package io.github.illuseahashmap.agent.runtime.application.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.GraphFamilyPrices;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Loopback only. The ordinary adapters serialize, bind and meter real HTTP requests. */
final class FamilyBudgetProbe implements AutoCloseable {
    final TestCallIssuer issuer = new TestCallIssuer();
    final AtomicInteger requests = new AtomicInteger();
    private final java.util.Set<String> ids = ConcurrentHashMap.newKeySet();
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpServer gateway;
    final String url;

    FamilyBudgetProbe(boolean reassign) throws Exception {
        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        url = "http://127.0.0.1:" + gateway.getAddress().getPort() + "/v1/chat/completions";
        gateway.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var request = mapper.readTree(exchange.getRequestBody());
                var id = UUID.fromString(exchange.getRequestHeaders().getFirst("X-Client-Request-Id"));
                int n = requests.incrementAndGet();
                if (!ids.add(id.toString()) || !"fixture".equals(request.path("model").asText())
                        || request.path("max_tokens").asInt(request.path("max_completion_tokens").asInt()) != 1000) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                String answer = "{\"approved\":true}";
                if (n == 1 || reassign && n == 3) {
                    answer = """
                            {"action":"TOOL_CALL","tool":"delegate_agent","arguments":{"expert":"%s"}}
                            """.formatted(n == 1 ? "warranty" : "service");
                } else if (n == 2 && reassign) {
                    answer = "{\"delegationStatus\":\"NOT_APPLICABLE\"}";
                }
                var body = mapper.writeValueAsBytes(Map.of(
                        "id", "local-" + n, "model", "fixture",
                        "choices", List.of(Map.of("index", 0, "finish_reason", "stop",
                                "message", Map.of("role", "assistant", "content", answer))),
                        "usage", Map.of("prompt_tokens", 20, "completion_tokens", 4, "total_tokens", 24)));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        gateway.start();
    }

    GraphFamilyPrices prices(long inputRate) {
        return new GraphFamilyPrices("""
                [{"tenantCode":"alpha","providerId":1,"resourceKey":"account:physical","baseUrl":"%s",
                  "version":"test-1","audience":"uat","rates":[
                    {"model":"fixture","inputCeiling":20000,"outputCeiling":1000,
                     "inputMicrosPerMillion":%d,"outputMicrosPerMillion":2000000},
                    {"model":"small","inputCeiling":3000,"outputCeiling":200,
                     "inputMicrosPerMillion":100000,"outputMicrosPerMillion":500000}]}]
                """.formatted(url, inputRate), issuer.trust());
    }

    @Override
    public void close() {
        gateway.stop(0);
    }
}
