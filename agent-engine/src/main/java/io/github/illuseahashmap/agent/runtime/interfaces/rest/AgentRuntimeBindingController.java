package io.github.illuseahashmap.agent.runtime.interfaces.rest;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

import io.github.illuseahashmap.agent.runtime.application.port.AgentRuntimeBinding;
import io.github.illuseahashmap.agent.runtime.application.port.AgentRuntimeBinding.Configuration;
import io.github.illuseahashmap.workflow.shared.context.CurrentPrincipalProvider;
import io.github.illuseahashmap.workflow.shared.context.TenantProvider;
import io.github.illuseahashmap.workflow.shared.exception.BusinessException;
import io.github.illuseahashmap.workflow.shared.exception.ErrorCode;
import io.github.illuseahashmap.workflow.shared.response.ApiResponse;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@RestController
@RequestMapping("/agents/versions/{versionId}/runtime")
@PreAuthorize("hasRole('PLATFORM_ADMIN') or hasAuthority('agent:manage')")
public class AgentRuntimeBindingController {
    private static final int MAX_BYTES = 16384;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();
    private final AgentRuntimeBinding store;
    private final TenantProvider tenant;
    private final CurrentPrincipalProvider principal;

    public AgentRuntimeBindingController(
            AgentRuntimeBinding store, TenantProvider tenant, CurrentPrincipalProvider principal) {
        this.store = store;
        this.tenant = tenant;
        this.principal = principal;
    }

    @GetMapping
    public ApiResponse<Configuration> read(@PathVariable long versionId) {
        return ApiResponse.ok(store.read(tenant.current().tenantCode(), versionId));
    }

    @PutMapping(consumes = {"application/json", "application/*+json"})
    public ApiResponse<Configuration> configure(
            @PathVariable long versionId, HttpServletRequest request) throws IOException {
        var command = parse(request.getInputStream().readNBytes(MAX_BYTES + 1));
        return ApiResponse.ok(
                store.configure(
                        tenant.current().tenantCode(),
                        versionId,
                        command,
                        principal.current().principalId()));
    }

    // Validate the original wire shape before mapping. Missing fields or scalar coercion must
    // never turn an enabled budget into an implicit "false" during a legacy configuration PUT.
    static Configuration parse(byte[] raw) {
        if (raw.length > MAX_BYTES) {
            throw invalid();
        }
        try {
            var root = JSON.readTree(raw);
            if (root == null || !root.isObject()) {
                throw invalid();
            }
            var limits = root.get("familyBudget");
            if (limits != null) {
                if (!limits.path("enabled").isBoolean()) {
                    throw invalid();
                }
                if (limits.get("enabled").booleanValue()) {
                    if (limits.size() != 3 || !integer(limits.path("maxTokens"))
                            || !integer(limits.path("maxCostMicros"))) {
                        throw invalid();
                    }
                } else if (limits.size() != 1) {
                    throw invalid();
                }
            }
            var command = JSON.treeToValue(root, Configuration.class);
            command.validate();
            return command;
        } catch (IOException malformed) {
            throw invalid();
        }
    }

    private static boolean integer(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong();
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.BAD_REQUEST, "Invalid runtime configuration");
    }
}
