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
import graal.systems.iam.AuditAction;
import graal.systems.iam.AuditActionPage;
import graal.systems.iam.AuditActionQuery;
import reactor.core.publisher.Mono;

/**
 * Le journal d'audit des actions (R2.4). {@link #record} n'est appele que par le point
 * d'interception unique de l'application ({@code AuditActionWebFilter}) : aucun droit n'y est
 * verifie, la ligne decrit une requete que la chaine de securite a deja authentifiee.
 */
public interface AuditActionManagerInputPort {

    /** Ajoute une ligne. En ajout seul : aucune methode ne modifie ni ne supprime une ligne. */
    Mono<Void> record(AuditAction action);

    /** Une page du journal du locataire, sous {@code /tenant/admin} ou {@code /audit/read}. */
    Mono<AuditActionPage> findAuditActions(Tenant tenant, AuditActionQuery query);

    /**
     * F8.10 : TOUTES les lignes qui passent les filtres (au plus
     * {@link graal.systems.iam.AuditActionQuery#EXPORT_MAX_ROWS}), de la plus recente a la plus
     * ancienne, lues par pages de curseur — jamais toute la table en memoire. Memes droits que la
     * lecture, verifies AVANT la premiere ligne : le {@code Mono} echoue (refus RBAC) avant que la
     * reponse ne parte, le {@code Flux} rendu ne porte plus que les lignes.
     */
    Mono<reactor.core.publisher.Flux<AuditAction>> exportAuditActions(Tenant tenant, AuditActionQuery query);
}
