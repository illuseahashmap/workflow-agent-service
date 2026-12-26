package io.github.illuseahashmap.workflow.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.port.AgentTool;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailureCategory;
import io.github.illuseahashmap.knowledge.ingestion.application.port.EmbeddingModelException;
import io.github.illuseahashmap.knowledge.retrieval.application.port.KnowledgeRetrievalUseCase;
import io.github.illuseahashmap.knowledge.retrieval.application.port.RunEvidenceStorePort;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Duration;
import java.util.Map;

class KnowledgeSearchAgentToolTest {
    @Test
    void partialSnapshotIsDeliveredWithRunBoundDirectoryAndReauthorizedWithoutLegacyTrace()
            throws Exception {
        var retrieval = mock(KnowledgeRetrievalUseCase.class);
        var snapshots =
                mock(
                        io.github.illuseahashmap.knowledge.retrieval.application.port
                                .RunEvidenceStorePort.class);
        when(snapshots.available(any())).thenReturn(true);
        var continuation =
                new io.github.illuseahashmap.knowledge.retrieval.application.port
                        .RunEvidenceStorePort.Continuation(
                        "knowledge-snapshot:one",
                        "a".repeat(64),
                        "directory-cursor",
                        1,
                        1,
                        true,
                        "2026-12-11T00:00:00Z");
        when(retrieval.searchForAgent(any(), eq("t"), eq(14L), eq("buyer")))
                .thenAnswer(
                        call -> {
                            var request =
                                    call.getArgument(
                                            0,
                                            io.github.illuseahashmap.knowledge.retrieval.domain
                                                    .RetrievalRequest.class);
                            assertThat(request.runEvidenceContext().runId()).isEqualTo(1);
                            assertThat(request.runEvidenceContext().principalId())
                                    .isEqualTo("buyer");
                            return new io.github.illuseahashmap.knowledge.retrieval.domain
                                            .RetrievalResult(
                                            io.github.illuseahashmap.knowledge.retrieval.domain
                                                    .RetrievalStatus.PARTIAL,
                                            java.util.List.of(),
                                            java.util.List.of(),
                                            "trace",
                                            "KEYWORD",
                                            java.util.List.of("omitted"),
                                            true)
                                    .withContinuation(continuation);
                        });
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton("retrieval", retrieval);
        beans.registerSingleton("snapshots", snapshots);
        var tool =
                new KnowledgeSearchAgentTool(
                        beans.getBeanProvider(KnowledgeRetrievalUseCase.class),
                        new ObjectMapper(),
                        beans.getBeanProvider(
                                io.github.illuseahashmap.knowledge.retrieval.application.port
                                        .RunEvidenceStorePort.class));
        var output =
                tool.execute(
                                new AgentTool.Request(
                                        "t",
                                        Map.of("query", "service"),
                                        Duration.ofSeconds(5),
                                        "trace",
                                        "step",
                                        null,
                                        1,
                                        "tool:1",
                                        14L,
                                        "buyer"))
                        .output();
        assertThat(new ObjectMapper().readTree(output).path("status").asText())
                .isEqualTo("PARTIAL");
        assertThat(output).contains("/_continuation/knowledge-snapshot:one/directory");
        tool.validateResultAccess(
                new AgentTool.ResultAccessContext("t", 14L, "buyer", "[]", "[]", 1), output);
        org.mockito.Mockito.verify(snapshots)
                .validate(
                        new io.github.illuseahashmap.knowledge.retrieval.application.port
                                .RunEvidenceStorePort.Access("t", 1, 14, "buyer"),
                        "knowledge-snapshot:one");
        var child = new AgentTool.ResultAccessContext("t", 14L, "buyer", "[\"knowledge_search\"]", null, 1);
        var access = new RunEvidenceStorePort.Access("t", 1, 14, "buyer");
        tool.validateDelegatedResultAccess(child, 20L, output);
        org.mockito.Mockito.verify(snapshots)
                .validateDelegated(access, 20L, "knowledge-snapshot:one");
        org.mockito.Mockito.doThrow(new IllegalStateException("Revoked"))
                .when(snapshots).validateDelegated(access, 20L, "knowledge-snapshot:one");
        assertThatThrownBy(() -> tool.validateDelegatedResultAccess(child, 20L, output))
                .isInstanceOfSatisfying(AgentExecutionException.class,
                        ex -> assertThat(ex.failure().errorCode()).isEqualTo("KNOWLEDGE_RESULT_ACCESS_REVOKED"));
        org.mockito.Mockito.verify(retrieval, org.mockito.Mockito.never())
                .validateResultAccess(
                        any(), org.mockito.ArgumentMatchers.anyLong(), any(), any(), any());
        assertThatThrownBy(
                        () ->
                                tool.validateResultAccess(
                                        new AgentTool.ResultAccessContext(
                                                "t", 14L, "buyer", "[]", "[]"),
                                        output))
                .isInstanceOf(AgentExecutionException.class);
    }

    @Test
    void partialApplicabilityIsNotDeliveredToTheModelAsAnAnswer() {
        var retrieval = mock(KnowledgeRetrievalUseCase.class);
        when(retrieval.searchForAgent(any(), eq("t"), eq(14L), eq("buyer")))
                .thenReturn(
                        new io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalResult(
                                io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalStatus
                                        .PARTIAL,
                                java.util.List.of(),
                                java.util.List.of(),
                                "trace",
                                "KEYWORD",
                                java.util.List.of("Missing subject-side policy"),
                                true));
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton("retrieval", retrieval);
        var tool =
                new KnowledgeSearchAgentTool(
                        beans.getBeanProvider(KnowledgeRetrievalUseCase.class), new ObjectMapper());
        assertThatThrownBy(
                        () ->
                                tool.execute(
                                        new AgentTool.Request(
                                                "t",
                                                Map.of("query", "采购可否套用检修制度"),
                                                Duration.ofSeconds(5),
                                                "trace",
                                                "step",
                                                null,
                                                1,
                                                "tool:1",
                                                14L,
                                                "buyer")))
                .isInstanceOfSatisfying(
                        AgentExecutionException.class,
                        e ->
                                assertThat(e.failure().errorCode())
                                        .isEqualTo("KNOWLEDGE_EVIDENCE_INSUFFICIENT"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 4})
    void registryDeliversLongEvidenceWholeOrReturnsExplicitInsufficiency(int count)
            throws Exception {
        var json = new ObjectMapper();
        var hits =
                new java.util.ArrayList<
                        io.github.illuseahashmap.knowledge.retrieval.domain.Evidence>();
        var citations =
                new java.util.ArrayList<
                        io.github.illuseahashmap.knowledge.retrieval.domain.Citation>();
        for (int i = 0; i < count; i++) {
            var ref =
                    new io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceReference(
                            io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceType.CHUNK,
                            "policy",
                            "1",
                            "block-" + i);
            String body = "甲".repeat(6000) + "必要时提交委员会" + i;
            hits.add(
                    new io.github.illuseahashmap.knowledge.retrieval.domain.ChunkEvidence(
                            ref, body, 0.5, "采购"));
            citations.add(
                    new io.github.illuseahashmap.knowledge.retrieval.domain.Citation(
                            "cite-" + i, ref, body));
        }
        var retrieval = mock(KnowledgeRetrievalUseCase.class);
        when(retrieval.searchForAgent(any(), eq("t"), eq(14L), eq("buyer")))
                .thenReturn(
                        new io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalResult(
                                io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalStatus
                                        .SUCCESS,
                                hits,
                                citations,
                                "trace",
                                "KEYWORD",
                                java.util.List.of(),
                                false));
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton("retrieval", retrieval);
        var registry =
                new io.github.illuseahashmap.agent.runtime.application.AgentToolRegistry(
                        java.util.List.of(
                                new KnowledgeSearchAgentTool(
                                        beans.getBeanProvider(KnowledgeRetrievalUseCase.class),
                                        json)));
        var request =
                new AgentTool.Request(
                        "t",
                        Map.of("query", "采购"),
                        Duration.ofSeconds(5),
                        "trace",
                        "step",
                        null,
                        1,
                        "tool:1",
                        14L,
                        "buyer");
        java.util.function.Supplier<String> call =
                () ->
                        registry.execute(
                                        "t",
                                        "[\"knowledge_search\"]",
                                        null,
                                        "knowledge_search",
                                        request)
                                .output();
        if (count == 2) {
            String output = call.get();
            assertThat(output.length()).isLessThanOrEqualTo(AgentTool.MAX_OUTPUT_CHARS);
            for (int i = 0; i < count; i++) {
                assertThat(output).containsOnlyOnce(citations.get(i).excerpt());
            }
        } else {
            assertThatThrownBy(call::get)
                    .isInstanceOfSatisfying(
                            AgentExecutionException.class,
                            ex ->
                                    assertThat(ex.failure().errorCode())
                                            .isEqualTo("KNOWLEDGE_EVIDENCE_BUDGET_EXCEEDED"));
        }
    }

    @Test
    void transientEmbeddingFailureBecomesRetryableAgentFailure() {
        assertFailure(
                new EmbeddingModelException("ARK_EMBEDDING_TIMEOUT", true),
                AgentFailureCategory.PROVIDER_TRANSIENT,
                true);
    }

    @Test
    void authenticationFailureBecomesPermanentAgentFailure() {
        assertFailure(
                new EmbeddingModelException("ARK_EMBEDDING_AUTHENTICATION", false),
                AgentFailureCategory.PROVIDER_PERMANENT,
                false);
    }

    private void assertFailure(
            EmbeddingModelException providerFailure,
            AgentFailureCategory category,
            boolean retryable) {
        @SuppressWarnings("unchecked")
        ObjectProvider<KnowledgeRetrievalUseCase> provider = mock(ObjectProvider.class);
        KnowledgeRetrievalUseCase retrieval = mock(KnowledgeRetrievalUseCase.class);
        when(provider.getIfAvailable()).thenReturn(retrieval);
        when(retrieval.searchForAgent(any(), eq("default"), eq(14L), eq("admin")))
                .thenThrow(providerFailure);
        var tool = new KnowledgeSearchAgentTool(provider, new ObjectMapper());
        var request =
                new AgentTool.Request(
                        "default",
                        Map.of("query", "采购规则"),
                        Duration.ofSeconds(5),
                        "trace",
                        "key",
                        null,
                        1,
                        "step",
                        14L,
                        "admin");

        assertThatThrownBy(() -> tool.execute(request))
                .isInstanceOf(AgentExecutionException.class)
                .satisfies(
                        error -> {
                            var failure = ((AgentExecutionException) error).failure();
                            assertThat(failure.errorCode()).isEqualTo(providerFailure.errorCode());
                            assertThat(failure.category()).isEqualTo(category);
                            assertThat(failure.retryable()).isEqualTo(retryable);
                        });
    }
}
