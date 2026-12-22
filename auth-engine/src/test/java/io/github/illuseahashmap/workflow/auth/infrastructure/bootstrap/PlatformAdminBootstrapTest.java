package io.github.illuseahashmap.workflow.auth.infrastructure.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.illuseahashmap.workflow.auth.application.port.PasswordHasher;
import io.github.illuseahashmap.workflow.auth.domain.AuthAuthorizationRepository;
import io.github.illuseahashmap.workflow.auth.domain.AuthMembershipRepository;
import io.github.illuseahashmap.workflow.auth.domain.AuthTenantRepository;
import io.github.illuseahashmap.workflow.auth.domain.AuthUser;
import io.github.illuseahashmap.workflow.auth.domain.AuthUserRepository;
import io.github.illuseahashmap.workflow.shared.context.TrustedDataAccessContext;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

class PlatformAdminBootstrapTest {
    private final AuthUserRepository users = mock(AuthUserRepository.class);
    private final AuthTenantRepository tenants = mock(AuthTenantRepository.class);
    private final AuthMembershipRepository memberships = mock(AuthMembershipRepository.class);
    private final AuthAuthorizationRepository roles = mock(AuthAuthorizationRepository.class);
    private final PasswordHasher hasher = mock(PasswordHasher.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final SimpleTransactionStatus status = new SimpleTransactionStatus();

    private PlatformAdminBootstrap bootstrap() {
        var properties = new PlatformAdminBootstrapProperties();
        properties.setUsername("admin");
        properties.setPassword("test-bootstrap-password");
        when(manager.getTransaction(any())).thenAnswer(invocation -> {
            assertThat(TrustedDataAccessContext.isSystemWorker()).isTrue();
            TransactionDefinition definition = invocation.getArgument(0);
            assertThat(definition.getPropagationBehavior())
                    .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            return status;
        });
        return new PlatformAdminBootstrap(properties, users, tenants, memberships, roles, hasher, manager);
    }

    @Test
    void trustedContextPrecedesTransactionAndExistingPasswordIsNotReset() {
        var bootstrap = bootstrap();
        var user = new AuthUser(1L, "user-id", "admin", "Admin", "existing-hash", "default", true, null, null);
        when(users.findByUsername("admin")).thenReturn(Optional.of(user));
        doAnswer(invocation -> {
            assertThat(TrustedDataAccessContext.isSystemWorker()).isTrue();
            return null;
        }).when(manager).commit(status);
        bootstrap.run(null);
        verify(manager).commit(status);
        verify(memberships).add("user-id", "default");
        verify(roles).grantRole("user-id", "*", "PLATFORM_ADMIN");
        verify(hasher, never()).hash(any());
        assertThat(TrustedDataAccessContext.isSystemWorker()).isFalse();
    }

    @Test
    void failedBootstrapRollsBackAndClearsContext() {
        var bootstrap = bootstrap();
        when(users.findByUsername("admin")).thenReturn(Optional.empty());
        when(tenants.findByTenantCode("default")).thenReturn(Optional.empty());
        doAnswer(invocation -> {
            assertThat(TrustedDataAccessContext.isSystemWorker()).isTrue();
            return null;
        }).when(manager).rollback(status);
        assertThatThrownBy(() -> bootstrap.run(null)).isInstanceOf(IllegalStateException.class);
        verify(manager).rollback(status);
        verify(manager, never()).commit(any());
        assertThat(TrustedDataAccessContext.isSystemWorker()).isFalse();
    }

    @Test
    void transactionAcquisitionFailureRestoresOuterContext() {
        var bootstrap = bootstrap();
        org.mockito.Mockito.doThrow(new IllegalStateException("connection unavailable"))
                .when(manager).getTransaction(any());
        TrustedDataAccessContext.runAsSystemWorker(() -> {
            assertThatThrownBy(() -> bootstrap.run(null)).isInstanceOf(IllegalStateException.class);
            assertThat(TrustedDataAccessContext.isSystemWorker()).isTrue();
        });
        assertThat(TrustedDataAccessContext.isSystemWorker()).isFalse();
    }
}
