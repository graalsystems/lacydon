package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * La liaison d'un job à une connexion de données de SON projet (ADR 0109, 2026-11-05) : le run reçoit les éléments de
 * la connexion en variables d'environnement {@code <prefix>_HOST}, {@code <prefix>_PASSWORD}… — les valeurs secrètes
 * par le Secret du run ({@code secretKeyRef}), jamais en clair dans le Job. Règles : {@link ConnectionBindingRules}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ConnectionBinding implements Serializable {

    public static final String SOURCE = "source";
    public static final String DESTINATION = "destination";

    /** Une connexion de données du projet du job ({@code /projects/{projectId}/connections}). */
    private String connectionId;
    /** {@value #SOURCE} ou {@value #DESTINATION} : une destination {@code s3} exige {@code /bucket/edit}. */
    private String role;
    /** {@code ^[A-Z][A-Z0-9_]{0,47}$}, unique dans le job. */
    private String prefix;
}
