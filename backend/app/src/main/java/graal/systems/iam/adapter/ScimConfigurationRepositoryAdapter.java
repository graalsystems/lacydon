package graal.systems.iam.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.ScimConfiguration;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** La configuration SCIM des locataires ({@code s_iam.scim_configuration}, ADR 0121). */
public interface ScimConfigurationRepositoryAdapter {

    /** La configuration du locataire, vide s'il n'en a aucune. */
    Mono<ScimConfiguration> findConfiguration(String tenantId);

    /** Écrit (crée ou remplace) la configuration du locataire. */
    Mono<ScimConfiguration> saveConfiguration(ScimConfiguration configuration);

    /** Retire la configuration : plus aucun jeton accepté. Rend vrai si une ligne existait. */
    Mono<Boolean> deleteConfiguration(String tenantId);

    /**
     * Note le dernier usage, au plus une écriture par minute et par locataire (un serveur SCIM reçoit des rafales :
     * une écriture par requête serait un coût sans information).
     */
    Mono<Void> touch(String tenantId, Instant now);
}
