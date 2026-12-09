package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;

/**
 * Une page du journal. {@code next} est le curseur de la page suivante, {@code null} sur la
 * derniere : il part dans l'en-tete {@code X-Cursor}, comme pour les logs d'un run.
 */
public record AuditActionPage(List<AuditAction> actions, AuditActionCursor next) {
}
