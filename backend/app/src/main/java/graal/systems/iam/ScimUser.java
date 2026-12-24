package graal.systems.iam;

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
 * A user as SCIM sees them (RFC 7643 §4.1, Microsoft Entra profile): the domain derives it from a graal record
 * ({@code s_iam.user}) and writes it there. {@code id} is the user's graal id.
 *
 * @param active {@code null} on input: unchanged (creation: active)
 */
public record ScimUser(String id, String userName, String externalId, Boolean active, String displayName,
                       String givenName, String familyName, String email, Instant created, Instant updated) {

    public ScimUser withId(String newId) {
        return new ScimUser(newId, this.userName, this.externalId, this.active, this.displayName, this.givenName,
                this.familyName, this.email, this.created, this.updated);
    }
}
