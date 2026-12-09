package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * Une clé de projet de la passerelle ({@code gk1.<locataire>.<id>.<secret>}). Seule l'empreinte
 * SHA-256 du secret est gardée ; la clé en clair n'est rendue qu'une fois, à la création.
 */
public record LlmKey(String id, String tenantId, String projectId, String name, String secretHash, String lastFour,
                     String createdBy, Instant created, Instant expires, Instant revoked, Instant lastUsed) {

    public boolean usableAt(Instant now) {
        return this.revoked == null && (this.expires == null || now.isBefore(this.expires));
    }
}
