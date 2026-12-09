package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Builder;

import java.time.Instant;

/**
 * Les filtres de {@code GET /audit/actions}. Tous facultatifs ; {@code after} est la position
 * decodee du curseur (la derniere ligne de la page precedente), {@code limit} la taille de page.
 */
@Builder
public record AuditActionQuery(
        Instant from,
        Instant to,
        String principalType,
        String principalId,
        String projectId,
        String action,
        String result,
        /* F8.10 : HUMAN, AGENT ou DEVICE. */
        String actor,
        /* F8.10 : READ ou WRITE. */
        String kind,
        /* 2026-12-05 : la référence externe posée au lancement d'un run. */
        String externalRef,
        AuditActionCursor after,
        int limit) {

    public static final int DEFAULT_LIMIT = 50;

    /** La meme requete, reprise apres {@code cursor} (null : depuis le debut). */
    public AuditActionQuery withAfter(AuditActionCursor cursor) {
        return new AuditActionQuery(from, to, principalType, principalId, projectId, action, result, actor, kind, externalRef, cursor, limit);
    }
    public static final int MAX_LIMIT = 200;
    /** Taille des pages qu'un export enchaine (il relit par curseur, jamais tout en memoire). */
    public static final int EXPORT_PAGE = 500;
    /** Plafond d'un export : au-dela, l'appelant resserre la fenetre {@code from}/{@code to}. */
    public static final int EXPORT_MAX_ROWS = 100_000;
}
