package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/**
 * F9.11 (2026-10-10) : le theme de la page de connexion du realm Keycloak d'un locataire — la marque
 * blanche cote serveur d'identite, posee par {@code PATCH /style} ({@code login_theme}).
 */
public interface RealmThemeAdapter {

    /** Pose {@code theme} comme theme de connexion (et de courriel) du realm du locataire. */
    Mono<Void> applyLoginTheme(Tenant tenant, String theme);

    /**
     * F9.11 (2026-10-11) : le client de la console du realm admet {@code newDomain} comme redirection
     * et origine web ({@code https://<domaine>/*}), et n'admet plus {@code oldDomain} (l'un ou l'autre
     * peut etre nul).
     */
    Mono<Void> applyCustomDomain(Tenant tenant, String oldDomain, String newDomain);
}
