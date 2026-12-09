package graal.systems.system;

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

import lombok.Data;

/**
 * Notification Microsoft Teams (lot L5, 2026-10-21) : un webhook entrant (connecteur ou Workflows). L'URL
 * est un SECRET du locataire — {@code secret} n'en porte que l'identifiant ; elle est lue au moment de
 * l'envoi et n'apparaît ni dans le contrat, ni en base côté job, ni dans un journal.
 */
@Data
public class TeamsNotification implements Notification {
    /** L'identifiant du secret du locataire dont la valeur est l'URL du webhook entrant. */
    private String secret;
    /** Titre de la carte (facultatif ; défaut : le sujet de l'alerte). */
    private String title;
}
