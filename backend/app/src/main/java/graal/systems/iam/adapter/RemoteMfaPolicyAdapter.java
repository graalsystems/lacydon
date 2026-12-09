package graal.systems.iam.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.iam.MfaPolicy;
import reactor.core.publisher.Mono;

import java.util.List;

/** F8.8 (2026-10-11) : la politique de double facteur, telle que le serveur d'identite l'applique. */
public interface RemoteMfaPolicyAdapter {

    /** La politique en place dans le realm du locataire (relue, jamais supposee). */
    Mono<MfaPolicy> findPolicy(Tenant tenant);

    /**
     * Applique {@code policy} au realm ; pour {@code ADMINS}, {@code administrators} sont les comptes
     * (identifiants Keycloak) a soumettre — les autres en sont retires.
     */
    Mono<Void> applyPolicy(Tenant tenant, MfaPolicy policy, List<String> administrators);
}
