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
 * Rotation du secret d'une identite ({@code rotateIdentitySecret}) : Keycloak simule, coffre reel
 * (ADR 0015). Ce que la route doit garantir : les deux copies du secret — client Keycloak et
 * {@code s_iam.identity.secret} scelle — changent ensemble, sous {@code IDENTITY_EDIT}.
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
        this.manager = new IdentityManager(instants, this.local, this.remote, this.rbac, this.store);

        this.tenant = new Tenant();
        this.tenant.setId("energie-demo");
        this.tenant.setName("energie-demo");
        this.tenant.setMetadata(new Metadata());

        this.oldSealed = this.store.seal(this.tenant, "identity:runner-1", "ancien-secret");
        Identity stored = new Identity();
        stored.setId("runner-1");
        stored.setName("previsions-runner");
        stored.setSecret(this.oldSealed);
        when(this.local.findIdentityById(this.tenant, "runner-1")).thenReturn(Mono.just(stored));
        when(this.local.findIdentityById(this.tenant, "inconnue")).thenReturn(Mono.empty());
        when(this.local.updateIdentity(eq(this.tenant), any(Identity.class)))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(1)));
        when(this.remote.regenerateSecret(eq(this.tenant), any(Identity.class))).thenReturn(Mono.just("nouveau-secret"));
        when(this.remote.readSecret(eq(this.tenant), any(Identity.class))).thenReturn(Mono.just("nouveau-secret"));
    }

    @SuppressWarnings("unchecked")
    private void rbacAllows() {
        when(this.rbac.doIfPermission(eq(this.tenant), eq(CommonActions.IDENTITY), eq("runner-1"), eq(CommonActions.IDENTITY_EDIT), any(Mono.class)))
                .thenAnswer(invocation -> invocation.getArgument(4));
    }

    @Test
    @DisplayName("Keycloak regenere, la base recoit le nouveau secret SCELLE, l'appelant recoit le clair")
    void rotation_regenere_puis_scelle() {
        rbacAllows();

        StepVerifier.create(this.manager.rotateIdentitySecret(this.tenant, "runner-1"))
                .assertNext(identity -> {
                    assertThat(identity.getId()).isEqualTo("runner-1");
                    assertThat(identity.getSecret()).isEqualTo("nouveau-secret");
                })
                .verifyComplete();

        verify(this.remote).regenerateSecret(eq(this.tenant), any(Identity.class));
        ArgumentCaptor<Identity> written = ArgumentCaptor.forClass(Identity.class);
        verify(this.local).updateIdentity(eq(this.tenant), written.capture());
        // Le secret ECRIT est verifie par le test suivant (la meme instance est remise en clair apres).
        assertThat(written.getValue().getUpdated()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("La valeur ECRITE en base est scellee, differente de l'ancienne, et s'ouvre sur le nouveau secret")
    void la_base_recoit_un_secret_scelle_different() {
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
                .doesNotContain("nouveau-secret")
                .isNotEqualTo(this.oldSealed);
        assertThat(this.store.isSealed(sealedAtWrite[0])).isTrue();
        assertThat(this.store.open(this.tenant, "identity:runner-1", sealedAtWrite[0])).isEqualTo("nouveau-secret");
    }

    @Test
    @DisplayName("Sans IDENTITY_EDIT : refus, Keycloak n'est pas appele, la base n'est pas touchee")
    @SuppressWarnings("unchecked")
    void refus_sans_identity_edit() {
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
    @DisplayName("Identite inconnue : vide (404 cote API), ni RBAC ni Keycloak")
    void identite_inconnue() {
        StepVerifier.create(this.manager.rotateIdentitySecret(this.tenant, "inconnue"))
                .verifyComplete();

        verify(this.remote, never()).regenerateSecret(any(), any());
        Mockito.verifyNoInteractions(this.rbac);
    }

    @Test
    @DisplayName("Echec de l'ecriture en base APRES la regeneration : l'erreur est renvoyee, pas avalee")
    void echec_base_apres_regeneration_renvoye() {
        rbacAllows();
        RuntimeException dbDown = new RuntimeException("base indisponible");
        when(this.local.updateIdentity(eq(this.tenant), any(Identity.class))).thenReturn(Mono.error(dbDown));

        StepVerifier.create(this.manager.rotateIdentitySecret(this.tenant, "runner-1"))
                .expectErrorMatches(error -> error instanceof graal.systems.core.InternalException ie
                        && "IDENTITY_SECRET_ROTATION_FAILED".equals(ie.getError().getCode()))
                .verify();

        verify(this.remote).regenerateSecret(eq(this.tenant), any(Identity.class));
    }

    @Test
    @DisplayName("Rotation concurrente : Keycloak a change entre-temps, la base converge vers SA valeur et c'est elle qui est rendue")
    void rotation_concurrente_converge_vers_keycloak() {
        rbacAllows();
        // Une autre rotation a regenere apres la notre : Keycloak porte « secret-B ».
        when(this.remote.readSecret(eq(this.tenant), any(Identity.class))).thenReturn(Mono.just("secret-B"));
        java.util.List<String> ecrits = new java.util.ArrayList<>();
        when(this.local.updateIdentity(eq(this.tenant), any(Identity.class))).thenAnswer(invocation -> {
            Identity i = invocation.getArgument(1);
            ecrits.add(this.store.open(this.tenant, "identity:runner-1", i.getSecret()));
            return Mono.just(i);
        });

        StepVerifier.create(this.manager.rotateIdentitySecret(this.tenant, "runner-1"))
                .assertNext(identity -> assertThat(identity.getSecret()).isEqualTo("secret-B"))
                .verifyComplete();

        assertThat(ecrits).containsExactly("nouveau-secret", "secret-B");
    }

    @Test
    @DisplayName("Divergence persistante : echec explicite apres les tentatives, jamais un 200 menteur")
    void divergence_persistante_echoue() {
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
