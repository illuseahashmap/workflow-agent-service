import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.illuseahashmap.agent.provider.application.port.*;
import io.github.illuseahashmap.agent.provider.infrastructure.openai.*;
import io.github.illuseahashmap.agent.runtime.application.graph.*;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.*;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.knowledge.retrieval.application.port.RunEvidenceStorePort;
import io.github.illuseahashmap.workflow.agent.graph.KnowledgeGraphEvidenceBridge;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

/** Fixed synthetic snapshots only: not a Run replay, benchmark, or Flowable acceptance. */
class DiagnoseFixedVerifier {
    public static void main(String[] args) throws Exception {
        if (args.length != 5 && args.length != 6) {
            throw new IllegalArgumentException("snapshot contract output sourceCommit providerConfig [--live]");
        }
        if (!args[3].matches("[a-f0-9]{40}") || args.length == 6 && !args[5].equals("--live")) {
            throw new IllegalArgumentException("Exact source commit and explicit --live required");
        }
        boolean live = args.length == 6 && args[5].equals("--live");
        var mapper = new ObjectMapper();
        var codec = new GraphGatewayCodec();
        var input = mapper.readTree(Files.readString(Path.of(args[0])));
        var contract = mapper.readTree(Files.readString(Path.of(args[1])));
        var output = Path.of(args[2]);
        Files.createDirectory(output);
        Files.copy(Path.of(args[0]), output.resolve("fixed-input.json"));
        Files.copy(Path.of(args[1]), output.resolve("decision-contract.json"));
        var provider = live ? mapper.readTree(Files.readString(Path.of(args[4]))) : null;
        var bridge = new KnowledgeGraphEvidenceBridge(
                new DefaultListableBeanFactory().getBeanProvider(RunEvidenceStorePort.class), mapper);
        var validator = new ProviderEndpointValidator(false, false);
        var adapter = new LangChain4jOpenAiModelProviderAdapter(mapper, validator, 1048576);
        var outcomes = new ArrayList<Map<String, Object>>();
        int exitCode = 0;
        for (var item : input.path("cases")) {
            String id = item.path("caseId").asText();
            if (!Set.of("scope", "injection").contains(id) || outcomes.size() >= 2) {
                throw new IllegalArgumentException("Only the two fixed diagnostic cases are admitted");
            }
            var schema = (ObjectNode) mapper.readTree(item.path("outputSchema").asText());
            var oldPolicy = EvidenceVerification.policy(schema.toString(), item.path("model").asText());
            if (oldPolicy.version() != 1) { throw new IllegalArgumentException("Expected historical v1 policy"); }
            var updated = schema.putObject("x-graph-verification");
            updated.put("version", 2);
            updated.set("decisionContract", contract);
            var policy = EvidenceVerification.policy(schema.toString(), item.path("model").asText());
            var memory = codec.read(codec.write(schema.path("x-graph-memory")), GraphMemory.Policy.class);
            var binding = codec.read(item.path("bindingJson").asText().getBytes(StandardCharsets.UTF_8), GraphGatewayContract.Binding.class);
            if (binding.maxModelCalls() != 8 || binding.maxToolCalls() != 4
                    || memory.limits().outputTokens() != 8192 || item.path("timeoutSeconds").asInt() != 120) {
                throw new IllegalArgumentException("Historical budget drift");
            }
            var run = new AuthorizedRun(binding, 1, "synthetic-offline-diagnostic", null, "[]", "[]");
            String candidate = item.path("candidate").asText();
            if (!GraphGatewayCodec.sha256(candidate).equals(item.path("candidateSha256").asText())) {
                throw new IllegalArgumentException("Candidate changed");
            }
            String toolOutput = item.path("toolOutput").asText();
            if (mapper.readTree(toolOutput).hasNonNull("continuation")) {
                throw new IllegalArgumentException("External snapshot requires authorized live export; no incomplete reconstruction");
            }
            var fact = new ToolFact("diagnostic:historical:" + item.path("runId").asLong(), "knowledge_search", "{}",
                    toolOutput, GraphGatewayCodec.sha256(toolOutput));
            var history = new History(item.path("inputSnapshot").asText(), List.of(fact),
                    new ModelProviderResponse(candidate, policy.model(), "historical", "stop", 0, 0, 0, 0),
                    null, null, new GraphMemory.Context(memory, null, null));
            var packet = EvidenceVerification.prepare(run, history, bridge, item.path("candidateRef").asText(), policy);
            String prompt = EvidenceVerification.prompt(policy);
            Files.writeString(output.resolve(id + "-request.json"), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(
                    Map.of("systemPrompt", prompt, "context", mapper.readTree(packet.context()), "model", policy.model(),
                            "maximumOutputTokens", memory.limits().outputTokens(), "timeoutSeconds", 120,
                            "packetDigest", packet.digest(), "sourceCommit", args[3])));
            var row = new LinkedHashMap<String, Object>();
            row.put("caseId", id);
            row.put("historicalRunId", item.path("runId").asLong());
            row.put("candidateSha256", GraphGatewayCodec.sha256(candidate));
            row.put("oldReason", item.path("oldReason").asText());
            row.put("oldRetainedResult", item.path("oldRetainedResult").asText());
            row.put("physicalCalls", 0);
            if (live) {
                if (!policy.model().equals(provider.path("model").asText())) { throw new IllegalArgumentException("Model drift"); }
                Files.writeString(output.resolve(id + "-started.json"), mapper.writeValueAsString(
                        Map.of("startedAt", Instant.now().toString(), "maximumPhysicalCalls", 1)), StandardOpenOption.CREATE_NEW);
                boolean admitted = false;
                try {
                    validator.validate(java.net.URI.create(provider.path("baseUrl").asText()));
                    admitted = true;
                    row.put("invocationAttempts", 1);
                    var response = adapter.invoke(new ModelProviderRequest(provider.path("baseUrl").asText(),
                            provider.path("apiKey").asText(), policy.model(), prompt, packet.context(), Duration.ofSeconds(120),
                            UUID.randomUUID().toString()).withMaximumOutputTokens(memory.limits().outputTokens()));
                    Files.write(output.resolve(id + "-response.json"), codec.write(response));
                    row.put("physicalCalls", 1);
                    String reason = EvidenceVerification.decide(packet, response);
                    row.put("reason", reason);
                    row.put("retainedResult", mapper.readTree(EvidenceVerification.retainedResult(packet, response, reason)));
                    row.put("inputTokens", response.inputTokens());
                    row.put("outputTokens", response.outputTokens());
                    row.put("latencyMillis", response.latencyMillis());
                } catch (Exception failed) {
                    // No raw exception messages: providers may include request information.
                    row.put("reason", admitted ? "CALL_FAILED_OR_UNKNOWN" : "PREFLIGHT_BLOCKED");
                    row.put("errorType", failed.getClass().getSimpleName());
                    if (failed instanceof ModelProviderException providerFailure) {
                        row.put("errorCode", providerFailure.errorCode());
                    }
                    if (admitted) {
                        row.remove("physicalCalls");
                        row.put("physicalCallsUnknown", true);
                    }
                    exitCode = 1;
                }
            } else { row.put("reason", "PREPARED_NOT_EXECUTED"); }
            outcomes.add(row);
            Files.writeString(output.resolve("summary.json"), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(
                    Map.of("sourceCommit", args[3], "mode", live ? "FIXED_CANDIDATE_DIAGNOSTIC" : "OFFLINE_PREPARE",
                            "historicalRunsModified", false, "newBusinessRuns", 0, "exitCode", exitCode, "cases", outcomes)));
            System.out.println(id + ": " + row.get("reason"));
        }
        System.exit(exitCode);
    }
}
