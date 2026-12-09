package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Session;
import graal.systems.system.SessionResult;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Les sessions interactives ({@code /sessions}, tag {@code sessions} du contrat ; ADR 0042 §5). Les
 * droits sont ceux de l'espace de travail {@code kernel} qui porte la session : créer =
 * {@code /workspace/create} sur le locataire (et {@code /project/edit} pour un projet), lire =
 * {@code /workspace/read} (ou {@code /project/read}), exécuter = {@code /workspace/edit} (ou
 * {@code /project/edit}) — comme ouvrir l'espace —, supprimer = {@code /workspace/delete}.
 */
public interface SessionManagerInputPort {

    /** Les sessions lisibles ; {@code inactive} : celles dont le dernier usage date de plus de {@code expirationMinutes}. */
    Flux<Session> findSessions(Tenant tenant, boolean inactive, int expirationMinutes);

    Mono<Session> createSession(Tenant tenant, String name, String infrastructureId, String instanceType, String projectId, String kernel);

    /** La session et l'état de son noyau ({@code status}). */
    Mono<Session> findSession(Tenant tenant, String id);

    Mono<SessionResult> runCell(Tenant tenant, String id, String code, Integer timeoutSeconds);

    /** Le DAG low-code traduit en pandas par le moteur, puis exécuté dans le noyau. */
    Mono<SessionResult> runDag(Tenant tenant, String id, String dag);

    Mono<Session> deleteSession(Tenant tenant, String id);
}
