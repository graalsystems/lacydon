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
 * Émet un JETON DE RUN (ADR 0029, étendu par l'ADR 0042 §2) à l'identité d'un job dont le run tourne :
 * le jeton que le run présente à la façade Iceberg ET au proxy MLflow de son projet, valable tant que le
 * run n'est pas terminé (le jeton Keycloak de l'identité expire en quelques minutes). Il ne donne aucun
 * droit que l'identité n'a pas.
 *
 * <p>L'appelant est lu dans le contexte de sécurité : seule l'identité du job (jeton CLIENT Keycloak,
 * pas un jeton de run) obtient un jeton, pour un run en cours d'un job de CE projet.</p>
 */
public interface RunTokenIssuer {

    /**
     * @return le jeton ; {@code FeatureDisabledException} si aucune clé n'est configurée,
     *         une erreur {@code UNAUTHORIZED} (403) si l'appelant n'est pas l'identité d'un run en cours du projet
     */
    Mono<String> issue(Tenant tenant, String projectId, String jobId, String runId);
}
