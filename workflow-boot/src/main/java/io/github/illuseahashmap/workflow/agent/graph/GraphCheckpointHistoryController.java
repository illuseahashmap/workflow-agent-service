package io.github.illuseahashmap.workflow.agent.graph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.agent.runtime.application.AgentRunQueryService;
import io.github.illuseahashmap.workflow.shared.context.TenantProvider;
import io.github.illuseahashmap.workflow.shared.exception.BusinessException;
import io.github.illuseahashmap.workflow.shared.exception.ErrorCode;
import io.github.illuseahashmap.workflow.shared.response.ApiResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Tenant authorization stays on the platform; Python alone decodes its checkpoint format. */
@RestController
@RequestMapping("/agent-runs")
@PreAuthorize("hasRole('PLATFORM_ADMIN') or hasAuthority('agent:run:read')")
public class GraphCheckpointHistoryController {
    private final AgentRunQueryService runs;
    private final TenantProvider tenants;
    private final ObjectMapper json;
    private final String endpoint;
    private final String token;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();

    public GraphCheckpointHistoryController(
            AgentRunQueryService runs,
            TenantProvider tenants,
            ObjectMapper json,
            @Value("${WORKFLOW_GRAPH_HISTORY_URL:}") String endpoint,
            @Value("${WORKFLOW_GRAPH_HISTORY_TOKEN:}") String token) {
        this.runs = runs;
        this.tenants = tenants;
        this.json = json;
        this.endpoint = endpoint;
        this.token = token;
        if (!endpoint.isBlank()) {
            var uri = URI.create(endpoint);
            boolean local =
                    "http".equals(uri.getScheme())
                            && java.util.Set.of("127.0.0.1", "localhost", "[::1]")
                                    .contains(uri.getHost());
            if ((!local && !"https".equals(uri.getScheme()))
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null
                    || token.length() < 32) {
                throw new IllegalArgumentException(
                        "Invalid checkpoint history service configuration");
            }
        }
    }

    @GetMapping("/{runId}/graph-checkpoints")
    public ApiResponse<java.util.Map<String, Object>> history(
            @PathVariable long runId,
            @RequestParam(required = false) String before,
            @RequestParam(defaultValue = "20") int limit) {
        if (limit < 1 || limit > 50 || (before != null && !before.matches("[a-f0-9-]{36}"))) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Invalid checkpoint pagination");
        }
        // Includes tenant ownership check even when the history service is not configured.
        var detail = runs.detail(runId);
        if (detail.graphTrace() == null) {
            return ApiResponse.ok(unavailable("NOT_APPLICABLE"));
        }
        if (endpoint.isBlank()) {
            return ApiResponse.ok(unavailable("NOT_CONFIGURED"));
        }
        String tenant = URLEncoder.encode(tenants.current().tenantCode(), StandardCharsets.UTF_8);
        var uri =
                URI.create(
                        endpoint.replaceAll("/+$", "")
                                + "/checkpoints?tenant="
                                + tenant
                                + "&runId="
                                + runId
                                + "&limit="
                                + limit
                                + (before == null ? "" : "&before=" + before));
        try {
            var request =
                    HttpRequest.newBuilder(uri)
                            .timeout(Duration.ofSeconds(8))
                            .header("Authorization", "Bearer " + token)
                            .GET()
                            .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200 || response.body().length() > 4_000_000) {
                return ApiResponse.ok(unavailable("UNAVAILABLE"));
            }
            var body = json.readTree(response.body());
            if (!body.path("items").isArray() || body.path("items").size() > limit) {
                return ApiResponse.ok(unavailable("UNAVAILABLE"));
            }
            var result = json.createObjectNode();
            result.put("availability", "AVAILABLE");
            result.set("items", body.path("items"));
            result.set("nextCursor", body.path("nextCursor"));
            result.put("order", "NEWEST_FIRST");
            return ApiResponse.ok(asMap(result));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return ApiResponse.ok(unavailable("UNAVAILABLE"));
        } catch (Exception unavailable) {
            // Do not leak DSNs, tokens or internal exception payloads to tenant users.
            return ApiResponse.ok(unavailable("UNAVAILABLE"));
        }
    }

    private java.util.Map<String, Object> asMap(JsonNode value) {
        return json.convertValue(
                value,
                new com.fasterxml.jackson.core.type.TypeReference<
                        java.util.Map<String, Object>>() {});
    }

    private java.util.Map<String, Object> unavailable(String status) {
        var result = json.createObjectNode();
        result.put("availability", status);
        result.putArray("items");
        result.putNull("nextCursor");
        return asMap(result);
    }
}
