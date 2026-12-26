package io.github.illuseahashmap.agent.runtime.interfaces.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.json.JsonMapper;

import io.github.illuseahashmap.agent.runtime.application.port.AgentRuntimeBinding.Configuration;
import io.github.illuseahashmap.agent.runtime.application.port.AgentRuntimeBinding.FamilyBudget;
import io.github.illuseahashmap.agent.runtime.application.port.AgentRuntimeBinding;
import io.github.illuseahashmap.workflow.shared.context.CurrentPrincipal;
import io.github.illuseahashmap.workflow.shared.context.TenantContext;
import io.github.illuseahashmap.workflow.shared.exception.BusinessException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.Set;

class AgentRuntimeBindingFamilyBudgetTest {
    private static final Configuration LEGACY = new Configuration("LANGGRAPH", "a".repeat(64), 2, 5, 3);
    private static final String HEADER = """
            {"backend":"LANGGRAPH","artifactDigest":"%s","stateSchemaVersion":2,
             "maxModelCalls":5,"maxToolCalls":3""".formatted(LEGACY.artifactDigest());

    private Configuration parse(String tail) {
        return AgentRuntimeBindingController.parse((HEADER + tail + "}").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void preservesLegacyWireShapeAndDistinguishesExplicitDisable() throws Exception {
        assertThat(parse("")).isEqualTo(LEGACY);
        assertThat(JsonMapper.builder().build().writeValueAsString(LEGACY)).doesNotContain("familyBudget");
        assertThat(parse(",\"familyBudget\":{\"enabled\":false}"))
                .isEqualTo(LEGACY.withFamilyBudget(new FamilyBudget(false, null, null)));
        assertThat(parse("""
                ,"familyBudget":{"enabled":true,"maxTokens":1,"maxCostMicros":1000000000000}
                """)).isEqualTo(LEGACY.withFamilyBudget(new FamilyBudget(true, 1L, 1_000_000_000_000L)));
        assertThatThrownBy(() -> Configuration.nativeRuntime().withFamilyBudget(
                new FamilyBudget(true, 1L, 1L)).validate()).isInstanceOf(BusinessException.class);
    }

    @Test
    void mvcPreservesLegacyShapeAndPostsExactIntegerCapsForTheAuthenticatedTenant() throws Exception {
        var store = mock(AgentRuntimeBinding.class);
        var current = new CurrentPrincipal("USER", "operator", "user", "operator", "alpha",
                Set.of("USER"), Set.of("agent:manage"));
        var mvc = MockMvcBuilders.standaloneSetup(new AgentRuntimeBindingController(
                store, () -> new TenantContext.TenantInfo("tenant-1", "alpha", "Alpha"), () -> current)).build();
        var limits = LEGACY.withFamilyBudget(new FamilyBudget(true, 1_000_000_000_000L, 1L));
        when(store.read("alpha", 42L)).thenReturn(LEGACY);
        when(store.configure("alpha", 42L, limits, "operator")).thenReturn(limits);
        String url = "/agents/versions/42/runtime";
        mvc.perform(get(url)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.maxModelCalls").value(5))
                .andExpect(jsonPath("$.data.familyBudget").doesNotHaveJsonPath());
        mvc.perform(put(url).contentType("application/json;charset=UTF-8").content(HEADER + """
                ,"familyBudget":{"enabled":true,"maxTokens":1000000000000,"maxCostMicros":1}}
                """)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.familyBudget.enabled").value(true))
                .andExpect(jsonPath("$.data.familyBudget.maxTokens").value(1_000_000_000_000L))
                .andExpect(jsonPath("$.data.familyBudget.maxCostMicros").value(1));
        verify(store).configure("alpha", 42L, limits, "operator");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "null", "false", "{}", "{\"enabled\":null}", "{\"enabled\":\"false\"}",
        "{\"enabled\":false,\"maxTokens\":null}", "{\"enabled\":false,\"enabled\":true}",
        "{\"enabled\":true}", "{\"enabled\":true,\"maxTokens\":1,\"maxCostMicros\":0}",
        "{\"enabled\":true,\"maxTokens\":-1,\"maxCostMicros\":1}",
        "{\"enabled\":true,\"maxTokens\":1.2,\"maxCostMicros\":1}",
        "{\"enabled\":true,\"maxTokens\":1,\"maxCostMicros\":1e2}",
        "{\"enabled\":true,\"maxTokens\":1,\"maxCostMicros\":\"1\"}",
        "{\"enabled\":true,\"maxTokens\":1000000000001,\"maxCostMicros\":1}",
        "{\"enabled\":true,\"maxTokens\":18446744073709551617,\"maxCostMicros\":1}",
        "{\"enabled\":true,\"maxTokens\":1,\"maxCostMicros\":1,\"price\":0}",
        "{\"enabled\":false},\"familyBudget\":{\"enabled\":false}",
        "{\"enabled\":false}} {\"other\":1"
    })
    void rejectsCoercionPartialBudgetsAndForgedRates(String value) {
        assertThatThrownBy(() -> parse(",\"familyBudget\":" + value))
                .isInstanceOf(BusinessException.class);
    }
}
