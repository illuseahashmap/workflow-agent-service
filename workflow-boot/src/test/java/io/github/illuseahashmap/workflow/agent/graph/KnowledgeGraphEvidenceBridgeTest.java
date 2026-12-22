package io.github.illuseahashmap.workflow.agent.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Binding;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphMemory;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.ToolFact;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.knowledge.retrieval.application.port.RunEvidenceStorePort;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceReference;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceType;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.util.List;
import java.util.Map;

class KnowledgeGraphEvidenceBridgeTest {
    private final ObjectMapper json = new ObjectMapper();
    private final RunEvidenceStorePort store = mock(RunEvidenceStorePort.class);
    private final AuthorizedRun run =
            new AuthorizedRun(
                    new Binding(
                            "t",
                            1,
                            2,
                            "a".repeat(64),
                            2,
                            "input:1",
                            "subject:1",
                            System.currentTimeMillis() + 60000,
                            10,
                            10),
                    1,
                    "buyer",
                    "p",
                    "[]",
                    "[]");
    private final RunEvidenceStorePort.Access access =
            new RunEvidenceStorePort.Access("t", 1, 2, "buyer");
    private final String pointer = "/_continuation/knowledge-snapshot:one/0";

    private KnowledgeGraphEvidenceBridge bridge() {
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("store", store);
        return new KnowledgeGraphEvidenceBridge(
                beans.getBeanProvider(RunEvidenceStorePort.class), json);
    }

    private ToolFact source() throws Exception {
        String output =
                json.writeValueAsString(
                        Map.of(
                                "status",
                                "PARTIAL",
                                "evidence",
                                List.of(),
                                "citations",
                                List.of(),
                                "continuation",
                                Map.of("snapshotRef", "knowledge-snapshot:one")));
        return new ToolFact(
                "tool-receipt:one",
                "knowledge_search",
                "{}",
                output,
                GraphGatewayCodec.sha256(output));
    }

    private GraphMemory.Action action(String path, int start, int size) {
        return new GraphMemory.Action(
                "READ_PAGE", "tool-receipt:one", path, null, null, 0, start, size);
    }

    @Test
    void pagesPreserveUnicodeAndReceiptBindingAndDoNotMarkReadsBeforePublication()
            throws Exception {
        when(store.text(access, "knowledge-snapshot:one", "0")).thenReturn("允许😀，偏远地区除外");
        var source = source();
        var bridge = bridge();
        var first = bridge.read(run, source, action(pointer, 0, 3));
        assertThat(first.content()).isEqualTo("允许😀");
        assertThat(first.end()).isEqualTo(3);
        assertThat(first.hasMore()).isTrue();
        assertThat(first.sourceDigest()).isEqualTo(source.outputDigest());
        assertThat(first.pointer()).isEqualTo(pointer);
        verify(store, never())
                .recordDelivered(any(), anyString(), anyString(), anyInt(), anyInt(), anyString());
        bridge.delivered(run, source, "read:1", first);
        verify(store).recordDelivered(access, "knowledge-snapshot:one", "0", 0, 3, "read:1");
        var last = bridge.read(run, source, action(pointer, 3, 100));
        assertThat(first.content() + last.content()).isEqualTo("允许😀，偏远地区除外");
        assertThat(last.hasMore()).isFalse();
    }

    @Test
    void directoryPageDoesNotCountAsBodyCoverage() throws Exception {
        when(store.text(access, "knowledge-snapshot:one", "directory"))
                .thenReturn("[{\"group\":0}]");
        var source = source();
        var bridge = bridge();
        var page =
                bridge.read(
                        run,
                        source,
                        action("/_continuation/knowledge-snapshot:one/directory", 0, 100));
        bridge.delivered(run, source, "read:directory", page);
        verify(store, never())
                .recordDelivered(any(), anyString(), anyString(), anyInt(), anyInt(), anyString());
    }

    @Test
    void eofReadDoesNotPublishEmptyCoverage() throws Exception {
        when(store.text(access, "knowledge-snapshot:one", "0")).thenReturn("abc");
        var source = source();
        var bridge = bridge();
        var page = bridge.read(run, source, action(pointer, 3, 10));
        assertThat(page.content()).isEmpty();
        bridge.delivered(run, source, "read:eof", page);
        verify(store, never())
                .recordDelivered(any(), anyString(), anyString(), anyInt(), anyInt(), anyString());
    }

    @Test
    void rejectsCrossSnapshotAndInvalidPointersBeforeReading() throws Exception {
        var source = source();
        var bridge = bridge();
        assertThatThrownBy(
                        () ->
                                bridge.read(
                                        run,
                                        source,
                                        action("/_continuation/knowledge-snapshot:other/0", 0, 10)))
                .isInstanceOf(AgentExecutionException.class);
        assertThatThrownBy(() -> bridge.read(run, source, action(pointer + "/../1", 0, 10)))
                .isInstanceOf(AgentExecutionException.class);
        verifyNoInteractions(store);
    }

    @Test
    void rechecksAuthorizationOnEveryReadAndFailsClosed() throws Exception {
        when(store.text(access, "knowledge-snapshot:one", "0"))
                .thenThrow(new IllegalStateException("revoked"));
        var source = source();
        assertThatThrownBy(() -> bridge().read(run, source, action(pointer, 0, 10)))
                .isInstanceOf(AgentExecutionException.class);
    }

    @Test
    void verifierReceivesUnquotedNeighborsWithoutPublishingDelivery() throws Exception {
        var ref = new EvidenceReference(EvidenceType.CHUNK, "doc", "v1", "chunk-2");
        var part = new RunEvidenceStorePort.Part(ref, "hash", "限制", "偏远地区除外", 0, 6);
        when(store.verificationGroups(access, "knowledge-snapshot:one"))
                .thenReturn(
                        List.of(
                                new RunEvidenceStorePort.Group(
                                        1, ref, List.of(part), false, true)));
        assertThat(bridge().originals(run, source()).getFirst().source())
                .isEqualTo("citation-chunk-2");
        assertThat(bridge().originals(run, source()))
                .extracting(o -> o.text())
                .containsExactly("偏远地区除外");
        verify(store, never())
                .recordDelivered(any(), anyString(), anyString(), anyInt(), anyInt(), anyString());
        when(store.verificationGroups(access, "knowledge-snapshot:one"))
                .thenThrow(new IllegalStateException());
        assertThatThrownBy(() -> bridge().originals(run, source()))
                .isInstanceOf(AgentExecutionException.class);
    }

    @Test
    void verifierReadsInlineTextWithTheActualCitationId() throws Exception {
        var ref = new EvidenceReference(EvidenceType.CHUNK, "doc", "v1", "chunk-2");
        var body =
                json.writeValueAsString(
                        Map.of(
                                "status",
                                "SUCCESS",
                                "evidence",
                                List.of(Map.of("reference", ref, "text", "仅远程")),
                                "citations",
                                List.of(
                                        Map.of(
                                                "reference",
                                                ref,
                                                "citationId",
                                                "citation-actual"))));
        var original =
                new ToolFact(
                        "tool:1", "knowledge_search", "{}", body, GraphGatewayCodec.sha256(body));
        var evidence = bridge().originals(run, original);
        assertThat(evidence.getFirst().source()).isEqualTo("citation-actual");
        assertThat(evidence.getFirst().text()).isEqualTo("仅远程");
        verifyNoInteractions(store);
    }

    @Test
    void finalValidationRejectsIncompleteRequiredGroups() throws Exception {
        when(store.coverage(access, "knowledge-snapshot:one"))
                .thenReturn(new RunEvidenceStorePort.Coverage(List.of(), false));
        var source = source();
        assertThatThrownBy(() -> bridge().verificationFact(run, source, true))
                .isInstanceOfSatisfying(
                        AgentExecutionException.class,
                        failure ->
                                assertThat(failure.failure().errorCode())
                                        .isEqualTo("AGENT_DECISION_UNVERIFIED"));
        verify(store, never()).coveredReferences(any(), anyString());
    }

    @Test
    void citationProjectionContainsOnlyFullyCoveredReferencesAndNeverMutatesOriginal()
            throws Exception {
        var ref = new EvidenceReference(EvidenceType.CHUNK, "doc", "v1", "chunk-2");
        when(store.coverage(access, "knowledge-snapshot:one"))
                .thenReturn(new RunEvidenceStorePort.Coverage(List.of(ref), true));
        var source = source();
        var projected = bridge().verificationFact(run, source, false);
        assertThat(
                        json.readTree(projected.output())
                                .path("citations")
                                .get(0)
                                .path("reference")
                                .path("locator")
                                .asText())
                .isEqualTo("chunk-2");
        assertThat(json.readTree(source.output()).path("citations")).isEmpty();
        assertThat(projected.outputDigest())
                .isEqualTo(GraphGatewayCodec.sha256(projected.output()));
        verify(store, never()).assertRequiredCovered(any(), anyString());
    }

    @Test
    void navigationSurvivesOmissionOfOriginalPreview() throws Exception {
        var navigation = bridge().navigation(source());
        assertThat(navigation.get("source")).isEqualTo("tool-receipt:one");
        assertThat(navigation.get("pointer"))
                .isEqualTo("/_continuation/knowledge-snapshot:one/directory");
        assertThat(navigation).doesNotContainKeys("text", "content");
    }

    @Test
    void ordinaryToolResultsStayUnchanged() {
        var source = new ToolFact("tool:1", "other", "{}", "{}", GraphGatewayCodec.sha256("{}"));
        assertThat(bridge().verificationFact(run, source, true)).isSameAs(source);
        assertThat(bridge().supports(source, pointer)).isFalse();
        verifyNoInteractions(store);
    }

    @Test
    void escapedLongPagesRemainWithinExistingEnvelopeBudget() throws Exception {
        when(store.text(access, "knowledge-snapshot:one", "0")).thenReturn("\u0001".repeat(5000));
        var page = bridge().read(run, source(), action(pointer, 0, 2048));
        assertThat(page.end()).isLessThan(2048);
        assertThat(json.writeValueAsBytes(page).length).isLessThan(8192);
        assertThat(page.hasMore()).isTrue();
    }
}
