/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.iam;

import java.time.Instant;
import java.util.Set;

/**
 * A personal token as the database keeps it (ADR 0138): never its value, only the SHA-256 digest of its secret.
 *
 * @param remoteUserId the account of the identity server its owner had when it was created: a user row taken over by
 *                     another account does not carry the token with it
 * @param expires      never {@code null}
 */
public record PersonalToken(String tenantId, String id, String userId, String remoteUserId, String name, Set<String> scopes,
                            String secretHash, String lastFour, Instant created, Instant expires, Instant revoked,
                            String revokedBy, Instant lastUsed) {

    public boolean usableAt(Instant now) {
        return this.revoked == null && this.expires != null && now.isBefore(this.expires);
    }

    @Override
    public String toString() {
        return "PersonalToken[" + this.tenantId + "/" + this.id + " of " + this.userId + "]";
    }
}
