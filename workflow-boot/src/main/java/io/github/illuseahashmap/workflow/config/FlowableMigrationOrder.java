package io.github.illuseahashmap.workflow.config;

import org.flowable.spring.boot.ProcessEngineConfigurationConfigurer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;

@Configuration(proxyBeanMethods = false)
class FlowableMigrationOrder {
    // Flowable resolves configurers before it can create its own tables in the shared schema.
    @Bean
    @ConditionalOnProperty(
            prefix = "spring.flyway",
            name = "enabled",
            havingValue = "true",
            matchIfMissing = true)
    @DependsOn("workflowFlyway")
    ProcessEngineConfigurationConfigurer platformSchemaReady() {
        return configuration -> {
            // The dependency above is the barrier. Keep Flowable's schema policy unchanged.
        };
    }
}
