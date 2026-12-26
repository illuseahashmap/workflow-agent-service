package io.github.illuseahashmap.workflow.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.illuseahashmap.workflow.config.TenantRlsDataSourcePostProcessor;
import io.github.illuseahashmap.workflow.observability.AgentRuntimeHealthMetrics;
import io.github.illuseahashmap.workflow.shared.context.TenantContext;
import io.github.illuseahashmap.workflow.shared.context.TrustedDataAccessContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class AgentRuntimeHealthMetricsRlsIntegrationTest {
    @Test
    void scheduledSnapshotAggregatesBothTenantsAndRestoresTheRestrictedSession() throws Exception {
        P17RoutingFixtureTest.withDatabase((url, user, password) -> {
            Flyway.configure().dataSource(url, user, password)
                    .locations("classpath:db/migration/platform").load().migrate();
            var source = new DriverManagerDataSource(url, user, password);
            var admin = new JdbcTemplate(source);
            seed(admin);
            String role = "health_" + UUID.randomUUID().toString().replace("-", "");
            admin.execute("CREATE ROLE " + role + " NOLOGIN NOSUPERUSER NOBYPASSRLS");
            try (var session = source.getConnection()) {
                admin.execute("GRANT USAGE ON SCHEMA public TO " + role);
                admin.execute("GRANT SELECT ON agent_run, platform_outbox_event TO " + role);
                try (var statement = session.createStatement()) {
                    statement.execute("SET ROLE " + role);
                }
                // Reuse one physical connection to detect leaked settings across borrows.
                var raw = new SingleConnectionDataSource(session, true);
                var scoped = (DataSource) new TenantRlsDataSourcePostProcessor()
                        .postProcessAfterInitialization(raw, "dataSource");
                var jdbc = new JdbcTemplate(scoped);
                var registry = new SimpleMeterRegistry();
                var metrics = new AgentRuntimeHealthMetrics(new NamedParameterJdbcTemplate(scoped), registry);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_run", Long.class)).isZero();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_outbox_event", Long.class)).isZero();
                metrics.refresh();
                assertPlatformTotals(registry);
                assertRestored(raw);
                var tenant = new TenantContext.TenantInfo("1", "health-a", "A");
                TenantContext.set(tenant);
                try {
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_run", Long.class)).isOne();
                    metrics.refresh();
                    assertPlatformTotals(registry);
                    assertRestored(raw);
                    assertThat(TenantContext.current()).isSameAs(tenant);
                    admin.execute("REVOKE SELECT ON platform_outbox_event FROM " + role);
                    assertThatThrownBy(metrics::refresh).isInstanceOf(DataAccessException.class);
                    assertRestored(raw);
                    assertThat(TenantContext.current()).isSameAs(tenant);
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_run", Long.class)).isOne();
                } finally {
                    TenantContext.clear();
                }
            } finally {
                admin.execute("DROP OWNED BY " + role);
                admin.execute("DROP ROLE " + role);
            }
        });
    }

    private static void assertRestored(DataSource raw) {
        assertThat(TrustedDataAccessContext.isSystemWorker()).isFalse();
        assertThat(new JdbcTemplate(raw).queryForObject("SELECT current_setting('app.system_worker')",
                String.class)).isEqualTo("false");
    }

    private static void assertPlatformTotals(SimpleMeterRegistry registry) {
        assertThat(registry.get("workflow.agent.runs.current").tag("status", "QUEUED").gauge().value()).isEqualTo(2);
        assertThat(registry.get("workflow.agent.runs.current").tag("status", "RUNNING").gauge().value()).isOne();
        assertThat(registry.get("workflow.agent.leases.expired.current").gauge().value()).isOne();
        assertThat(registry.get("workflow.agent.pause.requests.current").gauge().value()).isOne();
        assertThat(registry.get("workflow.agent.queue.oldest.age.seconds").gauge().value()).isPositive();
        assertThat(registry.get("workflow.agent.completion.ready.current").gauge().value()).isOne();
        assertThat(registry.get("workflow.agent.completion.deadletters.current").gauge().value()).isOne();
        assertThat(registry.getMeters()).hasSize(12).allSatisfy(meter -> {
            var id = meter.getId();
            if ("workflow.agent.runs.current".equals(id.getName())) {
                assertThat(id.getTags()).singleElement().satisfies(tag -> {
                    assertThat(tag.getKey()).isEqualTo("status");
                    assertThat(tag.getValue()).isIn("QUEUED", "RUNNING", "PAUSED", "SUCCEEDED", "FAILED", "TIMED_OUT", "CANCELLED");
                });
            } else {
                assertThat(id.getTags()).isEmpty();
            }
        });
    }

    private static void seed(JdbcTemplate admin) {
        admin.execute("""
                INSERT INTO agent_definition (tenant_code, agent_code, agent_name)
                VALUES ('health-a','first','First'),('health-b','second','Second');
                INSERT INTO agent_definition_version (tenant_code, definition_id, version)
                SELECT tenant_code, id, 1 FROM agent_definition WHERE tenant_code IN ('health-a','health-b');
                INSERT INTO agent_run (tenant_code, idempotency_key, agent_version_id, status, trigger_type,
                                       deadline_at, created_at)
                SELECT tenant_code, 'queued', id, 'QUEUED', 'MANUAL_TEST', now()+interval '1 hour',
                       now()-interval '5 minutes' FROM agent_definition_version WHERE tenant_code IN ('health-a','health-b');
                INSERT INTO agent_run (tenant_code, idempotency_key, agent_version_id, status, trigger_type,
                                       deadline_at, lease_owner, lease_expires_at, pause_requested_at)
                SELECT tenant_code, 'expired', id, 'RUNNING', 'MANUAL_TEST', now()+interval '1 hour',
                       'owner', now()-interval '1 minute', now() FROM agent_definition_version WHERE tenant_code='health-b';
                INSERT INTO platform_outbox_event (event_id, event_type, aggregate_type, aggregate_id,
                        tenant_code, trace_id, payload, status, next_attempt_at, created_at, updated_at)
                SELECT gen_random_uuid(), 'AgentRunCompleted.v1', 'AgentRun', id::text, tenant_code,
                       'trace', '{}', CASE WHEN tenant_code='health-a' THEN 'RETRY' ELSE 'DEAD_LETTER' END,
                       now(), now(), now() FROM agent_run WHERE status='QUEUED' AND tenant_code IN ('health-a','health-b')
                """);
    }
}
