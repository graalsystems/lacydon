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
 * Un utilisateur tel que SCIM le voit (RFC 7643 §4.1, profil de Microsoft Entra) : le domaine le tire d'une fiche graal
 * ({@code s_iam.user}) et l'y écrit. {@code id} est l'identifiant graal de l'utilisateur.
 *
 * @param active {@code null} en entrée : inchangé (création : actif)
 */
public record ScimUser(String id, String userName, String externalId, Boolean active, String displayName,
                       String givenName, String familyName, String email, Instant created, Instant updated) {

    public ScimUser withId(String newId) {
        return new ScimUser(newId, this.userName, this.externalId, this.active, this.displayName, this.givenName,
                this.familyName, this.email, this.created, this.updated);
    }
}
