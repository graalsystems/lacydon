package graal.systems.iam.adapter;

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

import graal.systems.core.Tenant;
import graal.systems.iam.IdentityProvider;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Set;

public interface RemoteIdentityProviderRegistryAdapter {

    Mono<IdentityProvider> createIdentityProvider(Tenant tenant, IdentityProvider identityProvider);

    Mono<Void> deleteIdentityProvider(Tenant tenant, IdentityProvider identityProvider);

    /** Reporte sur le serveur d'identité ce qu'il porte : nom affiché, identifiant et secret client. */
    Mono<Void> updateIdentityProvider(Tenant tenant, IdentityProvider identityProvider);

    /**
     * ADR 0128 : le fournisseur vers lequel la connexion au realm du locataire RENVOIE D'OFFICE (son identifiant,
     * alias chez le serveur d'identité), ou {@code null} pour rendre le formulaire du realm. Idempotent.
     */
    Mono<Void> redirectByDefault(Tenant tenant, String identityProviderId);

    /**
     * ADR 0129 — RÉSERVÉ À LA DÉCLARATION DE L'EXPLOITANT ({@code api.declaredIdentityProviders}), jamais appelé par
     * {@code IdentityProviderManager} ni atteignable par l'API publique : les fournisseurs {@code linked} relient
     * AUTOMATIQUEMENT, par adresse électronique, le compte existant du realm au premier passage (adresse tenue pour
     * vérifiée) ; si {@code revokeOthers}, tout autre fournisseur du realm qui le faisait cesse de le faire. Ne supprime
     * rien. Rend les changements faits (vide : rien écrit).
     */
    Mono<List<String>> convergeEmailLinking(Tenant tenant, Set<String> linked, boolean revokeOthers);

}
