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
import java.util.List;

/**
 * Un groupe tel que SCIM le voit (RFC 7643 §4.2) : un groupe graal géré par l'annuaire ({@code metadata.origin = scim},
 * ADR 0121 §4). {@code members} est {@code null} quand l'appelant ne les a pas demandés.
 */
public record ScimGroup(String id, String displayName, String externalId, List<Member> members, Instant created,
                        Instant updated) {

    /** Un membre : l'identifiant graal de l'utilisateur, et son nom pour l'affichage. */
    public record Member(String value, String display) {
    }
}
