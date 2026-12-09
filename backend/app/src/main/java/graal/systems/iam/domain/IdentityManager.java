package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.core.Identity;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.LocalIdentityRepositoryAdapter;
import graal.systems.iam.adapter.RemoteIdentityRegistryAdapter;
import graal.systems.iam.port.IdentityManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class IdentityManager implements IdentityManagerInputPort {

    private final InstantFactory instantFactory;
    private final LocalIdentityRepositoryAdapter localIdentityRepositoryAdapter;
    private final RemoteIdentityRegistryAdapter remoteIdentityRegistryAdapter;
    private final RbacService rbacService;
    /** Le coffre (ADR 0015) : le secret du client Keycloak est scelle en base, ouvert pour le domaine. */
    private final TenantSecretStore tenantSecretStore;

    /** Cle de scellement du secret d'une identite : liee a SON id, une valeur copiee d'une autre ne s'ouvre pas. */
    private static String secretKey(Identity identity) {
        return "identity:" + identity.getId();
    }

    /**
     * Ouvre le secret a la lecture. Le scheduler ({@code system}) en a besoin en clair pour ses
     * jetons {@code client_credentials} ; l'API, elle, ne le rend qu'en vue Internal
     * ({@code IdentityMixin}).
     */
    private Identity open(Tenant tenant, Identity identity) {
        if (identity.getSecret() != null) {
            identity.setSecret(this.tenantSecretStore.open(tenant, secretKey(identity), identity.getSecret()));
        }
        return identity;
    }

    private Identity sealed(Tenant tenant, Identity identity) {
        if (identity.getSecret() != null && !this.tenantSecretStore.isSealed(identity.getSecret())) {
            identity.setSecret(this.tenantSecretStore.seal(tenant, secretKey(identity), identity.getSecret()));
        }
        return identity;
    }

    @Override
    public Flux<Identity> findIdentities(Tenant tenant) {
        return this.localIdentityRepositoryAdapter.findIdentities(tenant)
                .filterWhen(i -> canRead(tenant, i.getId()))
                .map(i -> open(tenant, i));
    }

    @Override
    public Mono<Identity> findIdentityByName(Tenant tenant, String name) {
        return this.localIdentityRepositoryAdapter.findIdentityByName(tenant, name)
                .filterWhen(i -> canRead(tenant, i.getId()))
                .map(i -> open(tenant, i));
    }

    @Override
    public Mono<Identity> findIdentityById(Tenant tenant, String id) {
        return this.localIdentityRepositoryAdapter.findIdentityById(tenant, id)
                .filterWhen(i -> canRead(tenant, i.getId()))
                .map(i -> open(tenant, i));
    }

    /**
     * Balayage des lectures (2026-10-05) : tout membre lisait les comptes de service du locataire. Une
     * identité se lit par qui peut la lire, l'utiliser (la poser sur un job) ou la modifier — un droit
     * porté par le locataire (Tenant Member, Tenant Privileged, Tenant Administrator) vaut pour toutes ;
     * sinon elle n'existe pas pour l'appelant (liste filtrée, 404). Les ponts passent par
     * {@code InternalCall}, administrateur de la plateforme.
     */
    private Mono<Boolean> canRead(Tenant tenant, String id) {
        return this.rbacService.hasAnyPermissions(tenant, List.of(
                Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN),
                Scope.of(CommonActions.IDENTITY, id, CommonActions.IDENTITY_READ),
                Scope.of(CommonActions.IDENTITY, id, CommonActions.IDENTITY_USE),
                Scope.of(CommonActions.IDENTITY, id, CommonActions.IDENTITY_EDIT)));
    }

    @Override
    public Mono<Identity> createIdentity(Tenant tenant, Identity identity) {
        Instant now = this.instantFactory.now();
        identity.setUpdated(now);
        identity.setCreated(now);
        identity.setType("internal");
        identity.setId(UUID.randomUUID().toString());
        // TODO Transaction

        // Audit du 2026-10-03 : aucun droit n'était vérifié. /identity/create sur le locataire.
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.IDENTITY_CREATE,
                Mono.defer(() -> this.remoteIdentityRegistryAdapter.createIdentity(tenant, identity)
                .onErrorStop()
                .flatMap(remoteIdentity -> {
                    // Chantier 11 : la ligne en base recoit le secret SCELLE (s_iam.identity.secret
                    // le portait en clair) ; la reponse, elle, rend le clair — une fois.
                    String plaintext = remoteIdentity.getSecret();
                    return this.localIdentityRepositoryAdapter.createIdentity(tenant, sealed(tenant, remoteIdentity))
                            // Meme defaut que TenantManager (J2 §4bis n°5) : la compensation n'etait pas
                            // souscrite, le client Keycloak restait orphelin. On souscrit ET on repropage.
                            .onErrorResume(error -> {
                                log.error("Local identity {} could not be saved for tenant {}/{}: removing it from Keycloak",
                                        identity.getName(), tenant.getName(), tenant.getId(), error);
                                return this.remoteIdentityRegistryAdapter.deleteIdentity(tenant, remoteIdentity)
                                        .onErrorResume(cleanup -> {
                                            log.error("Remote identity {} could not be removed: it is orphaned", identity.getId(), cleanup);
                                            return Mono.empty();
                                        })
                                        .then(Mono.error(error));
                            })
                            .map(saved -> {
                                saved.setSecret(plaintext);
                                return saved;
                            });
                })));
    }

    @Override
    public Mono<Identity> updateIdentity(Tenant tenant, Identity oldIdentity, Identity newIdentity) {
        // Un PATCH passe par un aller-retour JSON de l'identite OUVERTE : rescelle avant d'ecrire.
        return this.rbacService.doIfPermission(tenant, CommonActions.IDENTITY, oldIdentity.getId(), CommonActions.IDENTITY_EDIT,
                this.localIdentityRepositoryAdapter.updateIdentity(tenant, sealed(tenant, newIdentity)).map(i -> open(tenant, i))
        );
    }

    /**
     * Rotation du secret d'une identite. Le secret vit a deux endroits — le client Keycloak (dont le
     * {@code clientId} est l'id de l'identite) et {@code s_iam.identity.secret}, scelle (ADR 0015) —
     * et un {@code PATCH} ne touche que le second : cette operation garde les deux alignes.
     *
     * <ol>
     *   <li>l'identite est lue ; inconnue, le resultat est vide (404 cote API) ;</li>
     *   <li>sous {@code IDENTITY_EDIT} sur l'identite, Keycloak regenere le secret du client —
     *       l'ancien est refuse des cet instant ;</li>
     *   <li>la ligne en base recoit le nouveau secret SCELLE ;</li>
     *   <li>l'identite est rendue avec le nouveau secret EN CLAIR, une seule fois, comme a la
     *       creation.</li>
     * </ol>
     *
     * <p><strong>Echec de l'ecriture en base apres la regeneration.</strong> Keycloak ne sait pas
     * remettre l'ancien secret : il n'y a pas de compensation possible. Le client porte alors le
     * nouveau secret et la base l'ancien, que Keycloak refuse — les jetons {@code client_credentials}
     * du scheduler echouent (401) tant que la base n'est pas realignee. L'erreur est journalisee en
     * ERROR (id de l'identite et du locataire, jamais le secret) puis RENVOYEE a l'appelant : pas de
     * succes silencieux. Le remede est de rejouer la rotation, qui regenere et reecrit les deux.</p>
     */
    @Override
    public Mono<Identity> rotateIdentitySecret(Tenant tenant, String id) {
        return this.localIdentityRepositoryAdapter.findIdentityById(tenant, id)
                .flatMap(identity -> this.rbacService.doIfPermission(tenant, CommonActions.IDENTITY, identity.getId(), CommonActions.IDENTITY_EDIT,
                        Mono.defer(() -> this.remoteIdentityRegistryAdapter.regenerateSecret(tenant, identity)
                                .flatMap(plaintext -> {
                                    identity.setSecret(plaintext);
                                    identity.setUpdated(this.instantFactory.now());
                                    return writeThenReconcile(tenant, identity, plaintext, RECONCILE_ATTEMPTS);
                                }))));
    }

    /** Tentatives de réconciliation base ← Keycloak avant de déclarer l'échec. */
    static final int RECONCILE_ATTEMPTS = 5;

    /**
     * Écrit {@code plaintext} (scellé) en base, puis RELIT le secret dans Keycloak : s'ils diffèrent,
     * une autre rotation a régénéré entre-temps, et c'est la valeur de Keycloak — la seule que Keycloak
     * accepte — qui doit finir en base. On recommence jusqu'à ce que l'écriture et la relecture
     * coïncident, au plus {@code attempts} fois.
     *
     * <p>Pourquoi pas un verrou optimiste sur {@code updated} : la course est dans KEYCLOAK. Deux
     * rotations A puis B régénèrent ; si A écrit en base en dernier, un verrou ferait échouer B
     * (409) et laisserait la base sur A pendant que Keycloak porte B — tous les runs en 401, deux
     * réponses sans alerte. Converger vers Keycloak rend l'état final juste quel que soit l'ordre, et
     * chaque appelant reçoit la valeur que Keycloak accepte réellement (revue sécurité du 2026-09-29).</p>
     */
    private Mono<Identity> writeThenReconcile(Tenant tenant, Identity identity, String plaintext, int attempts) {
        identity.setSecret(plaintext);
        identity.setUpdated(this.instantFactory.now());
        return this.localIdentityRepositoryAdapter.updateIdentity(tenant, sealed(tenant, identity))
                .onErrorResume(error -> {
                    log.error("Secret of identity {} regenerated in Keycloak but NOT saved for tenant {}/{}: "
                                    + "Keycloak and the database are out of sync until the rotation is replayed",
                            identity.getId(), tenant.getName(), tenant.getId(), error);
                    return Mono.error(StandardErrorCodes.IDENTITY_SECRET_ROTATION_FAILED.wrapAsException(identity.getId()));
                })
                .then(this.remoteIdentityRegistryAdapter.readSecret(tenant, identity))
                .flatMap(current -> {
                    if (current.equals(plaintext)) {
                        identity.setSecret(plaintext);
                        return Mono.just(identity);
                    }
                    if (attempts <= 1) {
                        log.error("Secret of identity {} still differs between Keycloak and the database for tenant {}/{} "
                                        + "after {} reconciliations: replay the rotation",
                                identity.getId(), tenant.getName(), tenant.getId(), RECONCILE_ATTEMPTS);
                        return Mono.error(StandardErrorCodes.IDENTITY_SECRET_ROTATION_FAILED.wrapAsException(identity.getId()));
                    }
                    log.warn("Secret of identity {} changed in Keycloak during its rotation (concurrent rotation?): reconciling",
                            identity.getId());
                    return writeThenReconcile(tenant, identity, current, attempts - 1);
                });
    }

    @Override
    public Mono<Identity> deleteIdentityById(Tenant tenant, String id) {
        // Audit du 2026-10-03 : AUCUN droit n'était vérifié — tout utilisateur du locataire supprimait
        // l'identité d'un job (son client Keycloak compris). /identity/delete sur l'identité.
        return this.localIdentityRepositoryAdapter.findIdentityById(tenant, id)
                .flatMap(identity -> this.rbacService.doIfPermission(tenant, CommonActions.IDENTITY, identity.getId(), CommonActions.IDENTITY_DELETE,
                        Mono.defer(() -> {
                            if (identity.isLocked()) {
                                return Mono.error(StandardErrorCodes.IDENTITY_LOCKED.wrapAsException(id));
                            }
                            return this.remoteIdentityRegistryAdapter.deleteIdentity(tenant, identity)
                                    .then(this.localIdentityRepositoryAdapter.deleteIdentityById(tenant, id))
                                    // Dette 17 : ses affectations comme principal (jeton machine : « client »,
                                    // son id) et celles posées SUR elle (Identity User…), APRÈS la suppression.
                                    .then(Mono.defer(() -> this.rbacService.forgetPrincipal(tenant, "client", identity.getId())))
                                    .then(Mono.defer(() -> this.rbacService.forgetResource(tenant, CommonActions.IDENTITY, identity.getId())))
                                    .thenReturn(identity);
                        })));
    }
}
