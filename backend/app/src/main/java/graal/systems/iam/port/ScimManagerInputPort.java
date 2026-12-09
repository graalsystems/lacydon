package graal.systems.iam.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.iam.ScimConfiguration;
import graal.systems.iam.ScimGroup;
import graal.systems.iam.ScimGroupChange;
import graal.systems.iam.ScimToken;
import graal.systems.iam.ScimUser;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Le provisionnement SCIM d'un locataire (ADR 0121) : l'administration de son jeton (Tenant Administrator,
 * {@code /tenant/admin}) et le serveur SCIM lui-même, authentifié par ce jeton et non par un JWT.
 */
public interface ScimManagerInputPort {

    // --- administration (JWT du locataire, /tenant/admin) -----------------------------------------------------

    /** La configuration, ou une configuration non armée si le locataire n'en a aucune. */
    Mono<ScimConfiguration> findConfiguration(Tenant tenant);

    /** Choisit (ou retire, {@code null}) le fournisseur d'identité de liaison. */
    Mono<ScimConfiguration> updateConfiguration(Tenant tenant, String identityProviderId);

    /** Crée ou fait tourner le jeton : l'ancien cesse aussitôt. Le jeton n'est rendu qu'ici. */
    Mono<ScimToken> rotateToken(Tenant tenant);

    /** Désarme : plus aucun jeton accepté ; les comptes provisionnés restent. */
    Mono<Boolean> deleteConfiguration(Tenant tenant);

    // --- serveur SCIM (jeton SCIM du locataire) ---------------------------------------------------------------

    /**
     * Le locataire si {@code authorization} porte SON jeton SCIM ; sinon {@code ScimException} 401, LA MÊME pour
     * un locataire inconnu, un SCIM non armé, un jeton absent ou faux. Comparaison en temps constant.
     */
    Mono<Tenant> authenticate(String tenantId, String authorization);

    Flux<ScimUser> findUsers(Tenant tenant);

    Mono<ScimUser> findUser(Tenant tenant, String id);

    Mono<ScimUser> createUser(Tenant tenant, ScimUser user);

    /** Remplace l'état SCIM de l'utilisateur ({@code PUT}, ou {@code PATCH} déjà appliqué) ; {@code null} : inchangé. */
    Mono<ScimUser> replaceUser(Tenant tenant, String id, ScimUser user);

    /** Vide si l'utilisateur est inconnu. */
    Mono<Boolean> deleteUser(Tenant tenant, String id);

    Flux<ScimGroup> findGroups(Tenant tenant, boolean members);

    Mono<ScimGroup> findGroup(Tenant tenant, String id, boolean members);

    Mono<ScimGroup> createGroup(Tenant tenant, ScimGroup group);

    Mono<ScimGroup> updateGroup(Tenant tenant, String id, ScimGroupChange change);

    /** Vide si le groupe est inconnu (ou n'est pas géré par SCIM). */
    Mono<Boolean> deleteGroup(Tenant tenant, String id);
}
