package io.github.illuseahashmap.workflow.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.illuseahashmap.workflow.auth.infrastructure.bootstrap.PlatformAdminBootstrap;
import io.github.illuseahashmap.workflow.auth.infrastructure.bootstrap.PlatformAdminBootstrapProperties;
import io.github.illuseahashmap.workflow.auth.infrastructure.persistence.JdbcAuthAuthorizationRepository;
import io.github.illuseahashmap.workflow.auth.infrastructure.persistence.JdbcAuthMembershipRepository;
import io.github.illuseahashmap.workflow.auth.infrastructure.persistence.JdbcAuthTenantRepository;
import io.github.illuseahashmap.workflow.auth.infrastructure.persistence.JdbcAuthUserRepository;
import io.github.illuseahashmap.workflow.auth.application.port.PasswordHasher;
import io.github.illuseahashmap.workflow.shared.context.TrustedDataAccessContext;
import java.net.URI;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

class PlatformAdminBootstrapRlsIntegrationTest {
    @Test
    void restrictedRoleBootstrapsOnceWithoutLeakingTrustOrResettingPassword() {
        String adminUrl = System.getenv("WORKFLOW_TEST_DATABASE_URL");
        String adminUser = System.getenv("WORKFLOW_TEST_DATABASE_USER");
        String adminPassword = System.getenv("WORKFLOW_TEST_DATABASE_PASSWORD");
        PostgreSQLContainer<?> container = null;
        if (adminUrl == null || adminUrl.isBlank()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(
                    org.testcontainers.DockerClientFactory.instance().isDockerAvailable());
            container = new PostgreSQLContainer<>("postgres:18.1");
            container.start();
            adminUrl = container.getJdbcUrl();
            adminUser = container.getUsername();
            adminPassword = container.getPassword();
        }
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "bootstrap_" + suffix;
        String role = "bootstrap_role_" + suffix;
        String password = UUID.randomUUID().toString();
        var admin = new JdbcTemplate(new DriverManagerDataSource(adminUrl, adminUser, adminPassword));
        admin.execute("CREATE DATABASE " + database);
        try {
            String url = "jdbc:postgresql://" + URI.create(adminUrl.substring(5)).getRawAuthority() + "/" + database;
            Flyway.configure().dataSource(url, adminUser, adminPassword)
                    .locations("classpath:db/migration/platform").load().migrate();
            var owner = new JdbcTemplate(new DriverManagerDataSource(url, adminUser, adminPassword));
            owner.execute("CREATE ROLE " + role + " LOGIN PASSWORD '" + password + "' NOSUPERUSER NOBYPASSRLS");
            try {
                owner.execute("GRANT USAGE ON SCHEMA public TO " + role);
                owner.execute("GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA public TO " + role);
                owner.execute("GRANT USAGE,SELECT ON ALL SEQUENCES IN SCHEMA public TO " + role);
                var raw = new DriverManagerDataSource(url, role, password);
                var ds = (DataSource) new TenantRlsDataSourcePostProcessor()
                        .postProcessAfterInitialization(raw, "dataSource");
                var jdbc = new JdbcTemplate(ds);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM workflow_tenant", Integer.class)).isZero();
                var client = JdbcClient.create(ds);
                var properties = new PlatformAdminBootstrapProperties();
                properties.setUsername("bootstrap_admin");
                properties.setPassword("initial-test-password");
                PasswordHasher hasher = org.mockito.Mockito.mock(PasswordHasher.class);
                org.mockito.Mockito.when(hasher.hash("initial-test-password")).thenReturn("initial-hash");
                var bootstrap = new PlatformAdminBootstrap(properties, new JdbcAuthUserRepository(client),
                        new JdbcAuthTenantRepository(client), new JdbcAuthMembershipRepository(client),
                        new JdbcAuthAuthorizationRepository(client), hasher, new DataSourceTransactionManager(ds));
                bootstrap.run(null);
                properties.setPassword("changed-test-password");
                bootstrap.run(null);
                assertThat(owner.queryForObject("SELECT count(*) FROM auth_user WHERE username='bootstrap_admin'", Integer.class)).isEqualTo(1);
                assertThat(owner.queryForObject("SELECT password_hash FROM auth_user WHERE username='bootstrap_admin'", String.class)).isEqualTo("initial-hash");
                assertThat(TrustedDataAccessContext.isSystemWorker()).isFalse();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM workflow_tenant", Integer.class)).isZero();
            } finally {
                owner.execute("DROP OWNED BY " + role);
                owner.execute("DROP ROLE " + role);
            }
        } finally {
            admin.execute("DROP DATABASE " + database);
            if (container != null) {
                container.stop();
            }
        }
    }
}
