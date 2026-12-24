// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.domain;

import graal.systems.core.Identity;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.iam.adapter.LocalIdentityRepositoryAdapter;
import graal.systems.iam.adapter.RemoteIdentityRegistryAdapter;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Rotation of an identity's secret ({@code rotateIdentitySecret}): Keycloak mocked, real vault
 * (ADR 0015). What the route must guarantee: both copies of the secret — Keycloak client and sealed
 * {@code s_iam.identity.secret} — change together, under {@code IDENTITY_EDIT}.
 */
class IdentityManagerRotationTest {

    private static final String SALT = "0123456789abcdef0123456789abcdef";
    private static final Instant NOW = Instant.parse("2026-09-29T10:00:00Z");

    private final EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore(SALT);
    private LocalIdentityRepositoryAdapter local;
    private RemoteIdentityRegistryAdapter remote;
    private RbacService rbac;
    private IdentityManager manager;
    private Tenant tenant;
    private String oldSealed;

    @BeforeEach
    void setUp() {
        InstantFactory instants = mock(InstantFactory.class);
        when(instants.now()).thenReturn(NOW);
        this.local = mock(LocalIdentityRepositoryAdapter.class);
        this.remote = mock(RemoteIdentityRegistryAdapter.class);
        this.rbac = mock(RbacService.class);
        this.manager = new IdentityManager(instants, this.local, this.remote, this.rbac, this.store, NobodyAdministers.of(this.rbac));

        this.tenant = new Tenant();
        this.tenant.setId("energie-demo");
        this.tenant.setName("energie-demo");
        this.tenant.setMetadata(new Metadata());

        this.oldSealed = this.store.seal(this.tenant, "identity:runner-1", "old-secret");
        Identity stored = new Identity();
        stored.setId("runner-1");
        stored.setName("previsions-runner");
        stored.setSecret(this.oldSealed);
        when(this.local.findIdentityById(this.tenant, "runner-1")).thenReturn(Mono.just(stored));
        when(this.local.findIdentityById(this.tenant, "unknown")).thenReturn(Mono.empty());
        when(this.local.updateIdentity(eq(this.tenant), any(Identity.class)))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(1)));
        when(this.remote.regenerateSecret(eq(this.tenant), any(Identity.class))).thenReturn(Mono.just("new-secret"));
        when(this.remote.readSecret(eq(this.tenant), any(Identity.class))).thenReturn(Mono.just("new-secret"));
    }

    @SuppressWarnings("unchecked")
    private void rbacAllows() {
        when(this.rbac.doIfPermission(eq(this.tenant), eq(CommonActions.IDENTITY), eq("runner-1"), eq(CommonActions.IDENTITY_EDIT), any(Mono.class)))
                .thenAnswer(invocation -> invocation.getArgument(4));
    }

    @Test
    @DisplayName("Keycloak regenerates, the database receives the new SEALED secret, the caller receives the clear text")
    void rotation_regenerates_then_seals() {
        rbacAllows();

        StepVerifier.create(this.manager.rotateIdentitySecret(this.tenant, "runner-1"))
                .assertNext(identity -> {
                    assertThat(identity.getId()).isEqualTo("runner-1");
                    assertThat(identity.getSecret()).isEqualTo("new-secret");
                })
                .verifyComplete();

        verify(this.remote).regenerateSecret(eq(this.tenant), any(Identity.class));
        ArgumentCaptor<Identity> written = ArgumentCaptor.forClass(Identity.class);
        verify(this.local).updateIdentity(eq(this.tenant), written.capture());
        // The secret WRITTEN is checked by the next test (the same instance is put back in plaintext afterwards).
        assertThat(written.getValue().getUpdated()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("The value WRITTEN to the database is sealed, different from the old one, and opens to the new secret")
    void the_database_receives_a_different_sealed_secret() {
        rbacAllows();
        String[] sealedAtWrite = new String[1];
        when(this.local.updateIdentity(eq(this.tenant), any(Identity.class))).thenAnswer(invocation -> {
            Identity identity = invocation.getArgument(1);
            sealedAtWrite[0] = identity.getSecret();
            return Mono.just(identity);
        });

        StepVerifier.create(this.manager.rotateIdentitySecret(this.tenant, "runner-1"))
                .expectNextCount(1)
                .verifyComplete();

        assertThat(sealedAtWrite[0])
                .isNotNull()
                .doesNotContain("new-secret")
                .isNotEqualTo(this.oldSealed);
        assertThat(this.store.isSealed(sealedAtWrite[0])).isTrue();
        assertThat(this.store.open(this.tenant, "identity:runner-1", sealedAtWrite[0])).isEqualTo("new-secret");
    }

    @Test
    @DisplayName("Without IDENTITY_EDIT: refusal, Keycloak is not called, the database is not touched")
    @SuppressWarnings("unchecked")
    void refusal_without_identity_edit() {
        IllegalStateException denied = new IllegalStateException("UNAUTHORIZED");
        when(this.rbac.doIfPermission(eq(this.tenant), eq(CommonActions.IDENTITY), eq("runner-1"), eq(CommonActions.IDENTITY_EDIT), any(Mono.class)))
                .thenReturn(Mono.error(denied));

        StepVerifier.create(this.manager.rotateIdentitySecret(this.tenant, "runner-1"))
                .expectErrorMatches(error -> error == denied)
                .verify();

        verify(this.remote, never()).regenerateSecret(any(), any());
        verify(this.local, never()).updateIdentity(any(), any());
    }

    @Test
    @DisplayName("Unknown identity: empty (404 on the API side), neither RBAC nor Keycloak")
    void unknown_identity() {
        StepVerifier.create(this.manager.rotateIdentitySecret(this.tenant, "unknown"))
                .verifyComplete();

        verify(this.remote, never()).regenerateSecret(any(), any());
        Mockito.verifyNoInteractions(this.rbac);
    }

    @Test
    @DisplayName("Database write failure AFTER the regeneration: the error is returned, not swallowed")
    void database_failure_after_regeneration_is_returned() {
        rbacAllows();
        RuntimeException dbDown = new RuntimeException("base unavailable");
        when(this.local.updateIdentity(eq(this.tenant), any(Identity.class))).thenReturn(Mono.error(dbDown));

        StepVerifier.create(this.manager.rotateIdentitySecret(this.tenant, "runner-1"))
                .expectErrorMatches(error -> error instanceof graal.systems.core.InternalException ie
                        && "IDENTITY_SECRET_ROTATION_FAILED".equals(ie.getError().getCode()))
                .verify();

        verify(this.remote).regenerateSecret(eq(this.tenant), any(Identity.class));
    }

    @Test
    @DisplayName("Concurrent rotation: Keycloak changed in the meantime, the database converges to ITS value and that is the one returned")
    void concurrent_rotation_converges_to_keycloak() {
        rbacAllows();
        // Another rotation regenerated after ours: Keycloak carries "secret-B".
        when(this.remote.readSecret(eq(this.tenant), any(Identity.class))).thenReturn(Mono.just("secret-B"));
        java.util.List<String> writtenEntries = new java.util.ArrayList<>();
        when(this.local.updateIdentity(eq(this.tenant), any(Identity.class))).thenAnswer(invocation -> {
            Identity i = invocation.getArgument(1);
            writtenEntries.add(this.store.open(this.tenant, "identity:runner-1", i.getSecret()));
            return Mono.just(i);
        });

        StepVerifier.create(this.manager.rotateIdentitySecret(this.tenant, "runner-1"))
                .assertNext(identity -> assertThat(identity.getSecret()).isEqualTo("secret-B"))
                .verifyComplete();

        assertThat(writtenEntries).containsExactly("new-secret", "secret-B");
    }

    @Test
    @DisplayName("Persistent divergence: explicit failure after the attempts, never a lying 200")
    void persistent_divergence_fails() {
        rbacAllows();
        java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
        when(this.remote.readSecret(eq(this.tenant), any(Identity.class)))
                .thenAnswer(invocation -> Mono.just("secret-" + n.incrementAndGet()));

        StepVerifier.create(this.manager.rotateIdentitySecret(this.tenant, "runner-1"))
                .expectErrorMatches(error -> error instanceof graal.systems.core.InternalException ie
                        && "IDENTITY_SECRET_ROTATION_FAILED".equals(ie.getError().getCode()))
                .verify();

        verify(this.local, org.mockito.Mockito.times(IdentityManager.RECONCILE_ATTEMPTS)).updateIdentity(eq(this.tenant), any(Identity.class));
    }
}
