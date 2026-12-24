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
 * A group as SCIM sees it (RFC 7643 §4.2): a graal group managed by the directory ({@code metadata.origin =
 * scim},
 * ADR 0121 §4). {@code members} is {@code null} when the caller did not ask for them.
 */
public record ScimGroup(String id, String displayName, String externalId, List<Member> members, Instant created,
                        Instant updated) {

    /** A member: the user's graal id, and their name for display. */
    public record Member(String value, String display) {
    }
}
