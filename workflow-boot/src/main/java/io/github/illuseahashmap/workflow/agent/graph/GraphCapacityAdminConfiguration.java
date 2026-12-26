package io.github.illuseahashmap.workflow.agent.graph;

import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.GraphFamilyPrices;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.GraphReceiptTrust;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcGraphCallReconciliation;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.JdbcGraphCapacityConfiguration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

@Configuration(proxyBeanMethods = false)
public class GraphCapacityAdminConfiguration {
    @Bean
    public GraphReceiptTrust graphReceiptTrust(
            @Value("${workflow.agent.graph.receipt.audience:}") String audience,
            @Value("${workflow.agent.graph.receipt.keys:}") String keys) {
        return new GraphReceiptTrust(audience, keys);
    }

    @Bean
    public GraphFamilyPrices graphFamilyPrices(
            @Value("${workflow.agent.graph.price-cards:}") String cards, GraphReceiptTrust trust) {
        return new GraphFamilyPrices(cards, trust);
    }

    @Bean
    public JdbcGraphCallReconciliation graphCallReconciliation(
            NamedParameterJdbcTemplate jdbc, GraphReceiptTrust trust) {
        return new JdbcGraphCallReconciliation(jdbc, trust);
    }

    @Bean
    public JdbcGraphCapacityConfiguration graphCapacityConfiguration(
            NamedParameterJdbcTemplate jdbc) {
        return new JdbcGraphCapacityConfiguration(jdbc);
    }
}
