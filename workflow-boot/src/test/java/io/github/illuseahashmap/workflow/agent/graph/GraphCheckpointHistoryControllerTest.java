package io.github.illuseahashmap.workflow.agent.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.github.illuseahashmap.agent.runtime.application.AgentRunQueryService;
import io.github.illuseahashmap.agent.runtime.application.dto.AgentRunDetailView;
import io.github.illuseahashmap.workflow.shared.context.TenantContext.TenantInfo;
import io.github.illuseahashmap.workflow.shared.context.TenantProvider;
import io.github.illuseahashmap.workflow.shared.exception.BusinessException;
import io.github.illuseahashmap.workflow.shared.exception.ErrorCode;
import io.github.illuseahashmap.workflow.shared.exception.GlobalExceptionHandler;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

class GraphCheckpointHistoryControllerTest {
    static AgentRunDetailView graph() {
        return new AgentRunDetailView(null, null, null, null, null, null, null, null, Map.of());
    }

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @EnableMethodSecurity
    @Import(GlobalExceptionHandler.class)
    static class Config {
        @Bean
        AgentRunQueryService runs() {
            return mock(AgentRunQueryService.class);
        }

        @Bean
        GraphCheckpointHistoryController controller(AgentRunQueryService runs) {
            return new GraphCheckpointHistoryController(
                    runs, () -> new TenantInfo("one", "one", "One"), new ObjectMapper(), "", "");
        }

        @Bean
        SecurityFilterChain security(HttpSecurity http) throws Exception {
            return http.authorizeHttpRequests(r -> r.anyRequest().authenticated()).build();
        }
    }

    @Test
    void permissionAndTenantGateApplyEvenWhenServiceDisabled() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Config.class);
            context.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
            var runs = context.getBean(AgentRunQueryService.class);
            mvc.perform(get("/agent-runs/69/graph-checkpoints").with(user("ordinary")))
                    .andExpect(status().isForbidden());
            verifyNoInteractions(runs);
            when(runs.detail(69)).thenThrow(new BusinessException(ErrorCode.NOT_FOUND, "missing"));
            mvc.perform(
                            get("/agent-runs/69/graph-checkpoints")
                                    .with(user("admin").roles("PLATFORM_ADMIN")))
                    .andExpect(status().isNotFound());
            doReturn(graph()).when(runs).detail(69);
            mvc.perform(
                            get("/agent-runs/69/graph-checkpoints")
                                    .with(
                                            user("reader")
                                                    .authorities(
                                                            new org.springframework.security.core
                                                                    .authority
                                                                    .SimpleGrantedAuthority(
                                                                    "agent:run:read"))))
                    .andExpect(status().isOk())
                    .andExpect(
                            org.springframework.test.web.servlet.result.MockMvcResultMatchers
                                    .jsonPath("$.data.availability")
                                    .value("NOT_CONFIGURED"));
        }
    }

    @Test
    void forwardsScopedIdentityAndCursorAndDistinguishesOutage() throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/checkpoints",
                exchange -> {
                    calls.incrementAndGet();
                    assertThat(exchange.getRequestHeaders().getFirst("Authorization"))
                            .isEqualTo("Bearer " + "t".repeat(32));
                    assertThat(exchange.getRequestURI().getQuery())
                            .contains(
                                    "tenant=one",
                                    "runId=69",
                                    "limit=2",
                                    "before=11111111-1111-1111-1111-111111111111");
                    byte[] body =
                            "{\"items\":[{\"checkpointId\":\"older\"}],\"nextCursor\":null}"
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        var runs = mock(AgentRunQueryService.class);
        doReturn(graph()).when(runs).detail(69);
        when(runs.detail(70)).thenThrow(new BusinessException(ErrorCode.NOT_FOUND, "missing"));
        TenantProvider tenants = () -> new TenantInfo("one", "one", "One");
        var controller =
                new GraphCheckpointHistoryController(
                        runs,
                        tenants,
                        new ObjectMapper(),
                        "http://127.0.0.1:" + server.getAddress().getPort(),
                        "t".repeat(32));
        try {
            assertThatThrownBy(() -> controller.history(70, null, 2))
                    .isInstanceOf(BusinessException.class);
            assertThat(calls).hasValue(0);
            var page = controller.history(69, "11111111-1111-1111-1111-111111111111", 2).data();
            assertThat(page.get("availability")).isEqualTo("AVAILABLE");
            assertThat(
                            new ObjectMapper()
                                    .valueToTree(page)
                                    .path("items")
                                    .get(0)
                                    .path("checkpointId")
                                    .asText())
                    .isEqualTo("older");
            assertThat(calls).hasValue(1);
            assertThatThrownBy(() -> controller.history(69, null, 1000))
                    .isInstanceOf(BusinessException.class);
        } finally {
            server.stop(0);
        }
        assertThat(controller.history(69, null, 2).data().get("availability"))
                .isEqualTo("UNAVAILABLE");
        assertThat(
                        new GraphCheckpointHistoryController(
                                        runs, tenants, new ObjectMapper(), "", "")
                                .history(69, null, 2)
                                .data()
                                .get("availability"))
                .isEqualTo("NOT_CONFIGURED");
    }
}
