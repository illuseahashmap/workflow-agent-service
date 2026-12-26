package io.github.illuseahashmap.workflow.agent.graph;

import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.GraphReceiptTrust;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcCallReconciliationPage.Row;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcGraphCallReconciliation;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcGraphCallReconciliation.Evidence;
import io.github.illuseahashmap.workflow.shared.context.CurrentPrincipal;
import io.github.illuseahashmap.workflow.shared.context.TrustedDataAccessContext;
import io.github.illuseahashmap.workflow.shared.response.ApiResponse;
import io.github.illuseahashmap.workflow.shared.response.PageResult;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/agent-runtime/call-reconciliations")
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
public class GraphCallReconciliationController {
    private final JdbcGraphCallReconciliation store;

    public GraphCallReconciliationController(JdbcGraphCallReconciliation store) {
        this.store = store;
    }

    @GetMapping("/page")
    public ApiResponse<PageResult<Row>> page(
            @RequestParam String tenantCode,
            @RequestParam(required = false) String runId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize,
            Authentication authentication) {
        operator(authentication);
        return ApiResponse.ok(TrustedDataAccessContext.runAsSystemWorker(
                () -> store.page(tenantCode, runId, status, pageNum, pageSize)));
    }

    @PostMapping(value = "/{token}/settle", consumes = "application/octet-stream")
    public ApiResponse<Map<String, String>> settle(
            @PathVariable UUID token, HttpServletRequest request, Authentication authentication)
            throws IOException {
        var actor = operator(authentication);
        final int limit = GraphReceiptTrust.MAX_BYTES;
        if (request.getContentLengthLong() > limit) {
            throw new MaxUploadSizeExceededException(limit);
        }
        var file = request.getInputStream().readNBytes(limit + 1);
        if (file.length > limit) {
            throw new MaxUploadSizeExceededException(limit);
        }
        return ApiResponse.ok(Map.of("status", TrustedDataAccessContext.runAsSystemWorker(
                () -> store.settle(token, file, actor))));
    }

    private String operator(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()
                || !(auth.getPrincipal() instanceof CurrentPrincipal principal)
                || !"USER".equals(principal.principalType())
                || !principal.roles().contains("PLATFORM_ADMIN")
                || principal.principalId() == null || principal.principalId().isBlank()) {
            throw new AccessDeniedException("A platform operator is required");
        }
        return principal.principalId();
    }

    @GetMapping
    public ApiResponse<List<Map<String, Object>>> pending() {
        return ApiResponse.ok(TrustedDataAccessContext.runAsSystemWorker(store::pending));
    }

    @PostMapping
    public ApiResponse<UUID> propose(@RequestBody Evidence command, Authentication authentication) {
        return ApiResponse.ok(
                TrustedDataAccessContext.runAsSystemWorker(
                        () -> store.propose(command, actor(authentication))));
    }

    public record Approval(String evidenceSha256) {}

    @PostMapping("/{id}/approve")
    public ApiResponse<Boolean> approve(
            @PathVariable UUID id, @RequestBody Approval command, Authentication authentication) {
        return ApiResponse.ok(
                TrustedDataAccessContext.runAsSystemWorker(
                        () -> store.approve(id, command.evidenceSha256(), actor(authentication))));
    }

    private String actor(Authentication authentication) {
        return authentication.getPrincipal() instanceof CurrentPrincipal principal
                ? principal.principalId()
                : authentication.getName();
    }
}
