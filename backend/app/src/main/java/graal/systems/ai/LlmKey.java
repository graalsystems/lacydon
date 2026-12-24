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
 * A project key of the gateway ({@code gk1.<tenant>.<id>.<secret>}). Only the SHA-256
 * digest of the secret is kept; the cleartext key is returned only once, at creation.
 */
public record LlmKey(String id, String tenantId, String projectId, String name, String secretHash, String lastFour,
                     String createdBy, Instant created, Instant expires, Instant revoked, Instant lastUsed) {

    public boolean usableAt(Instant now) {
        return this.revoked == null && (this.expires == null || now.isBefore(this.expires));
    }
}
