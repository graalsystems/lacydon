package graal.systems.code.adapter;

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
 * La définition low-code d'un run, lue DANS LE JOB (correctif du 2026-09-29,
 * {@code fix/lowcode-definition}). L'init-container {@code low-code} ne transporte plus la
 * définition : elle était collée dans la commande du conteneur, donc lisible par
 * {@code kubectl get pod -o yaml} depuis {@code graal-run}. Il n'envoie plus que la référence
 * {@code (job_id, run_id)} de son run ; le serveur relit la définition stockée.
 */
public interface LowCodeRunRepositoryAdapter {

    /**
     * Le run {@code runId} du job {@code jobId}, s'il existe et que le job est un job low-code ;
     * vide sinon.
     */
    Mono<LowCodeRun> findLowCodeRun(Tenant tenant, String jobId, String runId);

    /**
     * @param identityId l'identité sous laquelle le job tourne : seule elle peut télécharger le code
     * @param mode       le langage cible du job ({@code pandas}, {@code pyspark}…)
     * @param definition le DAG, en JSON
     */
    record LowCodeRun(String identityId, String mode, String definition) {
    }
}
