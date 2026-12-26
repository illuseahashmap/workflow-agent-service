package io.github.illuseahashmap.workflow.agent.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcGraphCallReconciliation;
import io.github.illuseahashmap.workflow.shared.context.CurrentPrincipal;
import io.github.illuseahashmap.workflow.shared.context.TrustedDataAccessContext;
import io.github.illuseahashmap.workflow.shared.exception.BusinessException;
import io.github.illuseahashmap.workflow.shared.exception.ErrorCode;
import io.github.illuseahashmap.workflow.shared.exception.GlobalExceptionHandler;
import io.github.illuseahashmap.workflow.shared.response.PageResult;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.List;
import java.util.Set;
import java.util.UUID;

class GraphCallReconciliationControllerTest {
    private static final String ROOT = "/agent-runtime/call-reconciliations";
    private static final String PLATFORM = "PLATFORM_ADMIN";

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @EnableMethodSecurity
    @Import({GraphCallReconciliationController.class, GlobalExceptionHandler.class})
    static class Config {
        @Bean
        JdbcGraphCallReconciliation store() {
            return mock(JdbcGraphCallReconciliation.class);
        }

        @Bean
        SecurityFilterChain security(HttpSecurity http) throws Exception {
            return http.authorizeHttpRequests(r -> r.anyRequest().authenticated()).build();
        }
    }

    private static RequestPostProcessor principal(String kind, String id, String role, String grantedRole) {
        var principal = new CurrentPrincipal(kind, id, "login-name", "Reviewer", "alpha", Set.of(role), Set.of());
        return authentication(new UsernamePasswordAuthenticationToken(
                principal, null, List.of(new SimpleGrantedAuthority("ROLE_" + grantedRole))));
    }

    @Test
    void pageAndFileImportRequireRealPlatformUserAndWritesRequireCsrf() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Config.class);
            context.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
            var store = context.getBean(JdbcGraphCallReconciliation.class);
            String endpoint = ROOT + "/" + UUID.randomUUID() + "/settle";
            for (RequestPostProcessor denied : List.of(
                    user("synthetic").roles(PLATFORM),
                    principal("USER", "tenant", "TENANT_ADMIN", "TENANT_ADMIN"),
                    principal("USER", "stale", "TENANT_ADMIN", PLATFORM),
                    principal("USER", "stale", PLATFORM, "TENANT_ADMIN"),
                    principal("USER", " ", PLATFORM, PLATFORM),
                    principal("SERVICE", "svc", PLATFORM, PLATFORM))) {
                mvc.perform(get(ROOT + "/page").param("tenantCode", "beta").with(denied))
                        .andExpect(status().isForbidden());
                mvc.perform(post(endpoint).with(denied).with(csrf().asHeader())
                                .contentType(MediaType.APPLICATION_OCTET_STREAM).content(new byte[] {1}))
                        .andExpect(status().isForbidden());
            }
            var admin = principal("USER", "operator-1", PLATFORM, PLATFORM);
            mvc.perform(post(endpoint).with(admin)
                            .contentType(MediaType.APPLICATION_OCTET_STREAM).content(new byte[] {1}))
                    .andExpect(status().isForbidden());
            mvc.perform(post(endpoint).with(admin).with(csrf().asHeader())
                            .contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isUnsupportedMediaType());
            mvc.perform(post(endpoint).with(admin).with(csrf().asHeader())
                            .contentType(MediaType.APPLICATION_OCTET_STREAM).content(new byte[8193]))
                    .andExpect(status().is(413));
            mvc.perform(post(ROOT + "/not-a-uuid/settle").with(admin).with(csrf().asHeader())
                            .contentType(MediaType.APPLICATION_OCTET_STREAM).content(new byte[] {1}))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
            verifyNoInteractions(store);
            assertThat(TrustedDataAccessContext.isSystemWorker()).isFalse();
        }
    }

    @Test
    void forwardsExactReceiptAndStableActorUnderScopedWorkerEvenOnConflict() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Config.class);
            context.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
            var store = context.getBean(JdbcGraphCallReconciliation.class);
            var admin = principal("USER", "operator-1", PLATFORM, PLATFORM);
            String run = "9007199254740993";
            doAnswer(call -> {
                assertThat(TrustedDataAccessContext.isSystemWorker()).isTrue();
                return new PageResult<>(0, 2, 10, List.of());
            }).when(store).page("beta", run, "PENDING", 2, 10);
            mvc.perform(get(ROOT + "/page").with(admin)
                            .param("tenantCode", "beta").param("runId", run)
                            .param("status", "PENDING").param("pageNum", "2").param("pageSize", "10"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.pageNum").value(2))
                    .andExpect(jsonPath("$.data.pageSize").value(10));
            verify(store).page("beta", run, "PENDING", 2, 10);
            assertThat(TrustedDataAccessContext.isSystemWorker()).isFalse();

            UUID token = UUID.randomUUID();
            byte[] raw = new byte[8192];
            raw[0] = (byte) 0xff;
            raw[1] = (byte) 0x80;
            raw[8191] = 10;
            doAnswer(call -> {
                assertThat(TrustedDataAccessContext.isSystemWorker()).isTrue();
                assertThat(call.<byte[]>getArgument(1)).containsExactly(raw);
                return "SETTLED";
            }).doAnswer(call -> {
                assertThat(TrustedDataAccessContext.isSystemWorker()).isTrue();
                throw new BusinessException(ErrorCode.CONFLICT, "Call already settled");
            }).when(store).settle(eq(token), any(byte[].class), eq("operator-1"));
            mvc.perform(post(ROOT + "/{token}/settle", token).with(admin).with(csrf().asHeader())
                            .contentType(MediaType.APPLICATION_OCTET_STREAM)
                            .header("X-Operator-Id", "untrusted").content(raw))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("SETTLED"));
            assertThat(TrustedDataAccessContext.isSystemWorker()).isFalse();
            mvc.perform(post(ROOT + "/{token}/settle", token).with(admin).with(csrf().asHeader())
                            .contentType(MediaType.APPLICATION_OCTET_STREAM).content(raw))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("CONFLICT"));
            assertThat(TrustedDataAccessContext.isSystemWorker()).isFalse();
        }
    }

    @Test
    void onlyPlatformOperatorsWithCsrfCanAttest() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Config.class);
            context.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
            var store = context.getBean(JdbcGraphCallReconciliation.class);
            String path = "/agent-runtime/call-reconciliations/" + UUID.randomUUID() + "/approve";
            String body = "{\"evidenceSha256\":\"" + "a".repeat(64) + "\"}";
            mvc.perform(
                            get("/agent-runtime/call-reconciliations")
                                    .with(user("tenant").roles("TENANT_ADMIN")))
                    .andExpect(status().isForbidden());
            mvc.perform(
                            post(path)
                                    .with(user("admin").roles("PLATFORM_ADMIN"))
                                    .contentType("application/json")
                                    .content(body))
                    .andExpect(status().isForbidden());
            mvc.perform(
                            post(path)
                                    .with(user("tenant").roles("TENANT_ADMIN"))
                                    .with(csrf())
                                    .contentType("application/json")
                                    .content(body))
                    .andExpect(status().isForbidden());
            verifyNoInteractions(store);
            doAnswer(
                            call -> {
                                assertThat(TrustedDataAccessContext.isSystemWorker()).isTrue();
                                return true;
                            })
                    .when(store)
                    .approve(any(), eq("a".repeat(64)), eq("reviewer"));
            mvc.perform(
                            post(path)
                                    .with(user("reviewer").roles("PLATFORM_ADMIN"))
                                    .with(csrf())
                                    .contentType("application/json")
                                    .content(body))
                    .andExpect(status().isOk());
            assertThat(TrustedDataAccessContext.isSystemWorker()).isFalse();
        }
    }
}
