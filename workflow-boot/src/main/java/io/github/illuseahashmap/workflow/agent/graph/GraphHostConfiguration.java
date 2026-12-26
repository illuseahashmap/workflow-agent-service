package io.github.illuseahashmap.workflow.agent.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.agent.definition.domain.AgentDefinitionVersionRepository;
import io.github.illuseahashmap.agent.provider.application.ModelProviderRegistry;
import io.github.illuseahashmap.agent.provider.application.port.AgentCredentialResolver;
import io.github.illuseahashmap.agent.provider.domain.AgentProviderRepository;
import io.github.illuseahashmap.agent.runtime.application.AgentOutputSchemaValidator;
import io.github.illuseahashmap.agent.runtime.application.AgentToolRegistry;
import io.github.illuseahashmap.agent.runtime.application.checkpoint.CheckpointContextPolicy;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphCandidateGate;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphCapacityGateway;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphCognitionGateway;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphCompletionService;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphToolGateway;
import io.github.illuseahashmap.agent.runtime.application.port.AgentRunEventPublisher;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.GraphFamilyPrices;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.GraphReceiptTrust;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcGraphCallCapacityStore;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcGraphCognitionStore;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcGraphCompletionStore;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcGraphExecutionStore;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcGraphReferenceStore;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcGraphResourceConfiguration;
import io.github.illuseahashmap.agent.runtime.interfaces.rest.GraphGatewayProtocol;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@Import(GraphCapacityAdminConfiguration.class)
@ConditionalOnProperty(name = "workflow.agent.graph.enabled", havingValue = "true")
public class GraphHostConfiguration {
    @Bean
    public GraphCompletionService graphCompletionService(
            NamedParameterJdbcTemplate jdbc,
            JdbcGraphExecutionStore executions,
            AgentDefinitionVersionRepository versions,
            AgentToolRegistry tools,
            AgentOutputSchemaValidator schemas,
            CheckpointContextPolicy budget,
            ObjectMapper json,
            AgentRunEventPublisher publisher,
            org.springframework.beans.factory.ObjectProvider<
                            io.github.illuseahashmap.agent.runtime.application.port
                                    .GraphExternalEvidencePort>
                    externalProvider) {
        var external =
                externalProvider.getIfAvailable(
                        () ->
                                io.github.illuseahashmap.agent.runtime.application.port
                                        .GraphExternalEvidencePort.NONE);
        return new GraphCompletionService(
                new JdbcGraphCompletionStore(jdbc, executions, new GraphGatewayCodec()),
                versions,
                tools,
                new GraphCandidateGate(schemas, json, budget, external),
                publisher,
                json,
                new io.github.illuseahashmap.agent.runtime.infrastructure.persistence
                        .JdbcVerificationLedger(jdbc, executions),
                external);
    }

    @Bean(name = "graphCompletionScheduler")
    public ThreadPoolTaskScheduler graphCompletionScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("graph-completion-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(15);
        return scheduler;
    }

    @Bean
    public GraphHostSettings graphHostSettings(
            @Value("${workflow.agent.graph.worker-token}") String token,
            @Value("${workflow.agent.graph.artifact-digest}") String artifact,
            @Value("${workflow.agent.graph.lease-seconds:90}") int lease,
            @Value("${workflow.agent.graph.allow-loopback-http:false}") boolean loopback) {
        return new GraphHostSettings(token, artifact, lease, loopback);
    }

    @Bean
    public io.github.illuseahashmap.agent.runtime.application.port.GraphDelegationPort graphDelegations(
            NamedParameterJdbcTemplate jdbc, JdbcGraphExecutionStore executions) {
        return new io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcGraphDelegationStore(
                jdbc, executions, new GraphGatewayCodec());
    }

    @Bean
    public JdbcGraphExecutionStore graphExecutions(NamedParameterJdbcTemplate jdbc, GraphFamilyPrices prices) {
        return new JdbcGraphExecutionStore(jdbc, new GraphGatewayCodec(), prices);
    }

    @Bean
    public JdbcGraphResourceConfiguration graphResources(NamedParameterJdbcTemplate jdbc) {
        return new JdbcGraphResourceConfiguration(jdbc);
    }

    @Bean
    public JdbcGraphCallCapacityStore graphCallCapacity(
            NamedParameterJdbcTemplate jdbc, JdbcGraphExecutionStore executions,
            GraphReceiptTrust trust) {
        return new JdbcGraphCallCapacityStore(jdbc, executions, new GraphGatewayCodec(), trust.audience());
    }

    @Bean
    public GraphCallRecoveryWorker graphCallRecoveryWorker(JdbcGraphCallCapacityStore capacity) {
        return new GraphCallRecoveryWorker(capacity);
    }

    @Bean
    public GraphGatewayProtocol graphProtocol(
            NamedParameterJdbcTemplate jdbc,
            JdbcGraphExecutionStore executions,
            JdbcGraphCallCapacityStore capacity,
            JdbcGraphResourceConfiguration resources,
            AgentToolRegistry registry,
            AgentDefinitionVersionRepository versions,
            AgentProviderRepository providers,
            AgentCredentialResolver credentials,
            ModelProviderRegistry models,
            AgentOutputSchemaValidator schemas,
            CheckpointContextPolicy budget,
            ObjectMapper mapper,
            org.springframework.beans.factory.ObjectProvider<
                            io.github.illuseahashmap.agent.runtime.application.port
                                    .GraphExternalEvidencePort>
                    externalProvider) {
        var external =
                externalProvider.getIfAvailable(
                        () ->
                                io.github.illuseahashmap.agent.runtime.application.port
                                        .GraphExternalEvidencePort.NONE);
        var codec = new GraphGatewayCodec();
        var tools =
                new GraphToolGateway(
                        executions,
                        new JdbcGraphReferenceStore(jdbc, executions, codec),
                        registry,
                        codec);
        var cognition =
                new GraphCognitionGateway(
                        tools,
                        executions,
                        new JdbcGraphCognitionStore(jdbc, executions, codec, external),
                        versions,
                        providers,
                        credentials,
                        models,
                        registry,
                        schemas,
                        budget,
                        mapper,
                        codec,
                        external,
                        new io.github.illuseahashmap.agent.runtime.application.graph
                                .GraphEvidenceVerifier(
                                new io.github.illuseahashmap.agent.runtime.infrastructure
                                        .persistence.JdbcVerificationLedger(jdbc, executions),
                                capacity,
                                resources,
                                executions,
                                providers,
                                credentials,
                                models,
                                external));
        return new GraphGatewayProtocol(
                new GraphCapacityGateway(cognition, executions, capacity, resources, codec), codec);
    }

    public record GraphHostSettings(
            String workerToken,
            String artifactDigest,
            int leaseSeconds,
            boolean allowLoopbackHttp) {
        public GraphHostSettings {
            require(workerToken != null && workerToken.matches("[A-Za-z0-9_.:-]{32,256}"));
            GraphGatewayContract.digest(artifactDigest);
            require(leaseSeconds >= 30 && leaseSeconds <= 120);
        }

        @Override
        public String toString() {
            return "GraphHostSettings[token=REDACTED]";
        }
    }
}
