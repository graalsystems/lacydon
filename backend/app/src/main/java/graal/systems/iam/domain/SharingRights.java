package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.adapter.HeldPermission;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * One gives only what one holds (ADR 0143): the comparison between a role and what a sharer holds, for a user whose
 * right to share is {@code /<type>/grant} rather than a wildcard over the type.
 */
final class SharingRights {

    /**
     * What built-in roles carry, that nothing checks and that a custom role can not carry: giving it gives nothing.
     * A closed list: a permission that is not in it is compared. One that starts being checked leaves it.
     */
    static final Set<String> INERT = Set.of(
            "/bridge/admin",
            "/bucket/admin",
            "/catalog/admin",
            "/datastore/admin",
            "/datawarehouse/admin",
            "/device/admin",
            "/endpoint/admin",
            "/enrollment/admin",
            "/enrollment/edit",
            "/experiment/admin",
            "/infrastructure/admin",
            "/infrastructure/execute",
            "/job/inspect",
            "/project/inspect",
            "/secret/admin",
            "/secret/inspect",
            "/stream/admin",
            "/workflow/admin",
            "/workspace/admin");

    private SharingRights() {
    }

    /** Whether the pattern {@code held} covers {@code wanted}, itself a permission or a wildcard. */
    static boolean covers(String held, String wanted) {
        return held.equals(wanted)
                || (held.endsWith("/*") && wanted.startsWith(held.substring(0, held.length() - 1)));
    }

    static boolean holds(Collection<HeldPermission> held, String wanted) {
        return held.stream().anyMatch(h -> covers(h.permission(), wanted));
    }

    /** The permissions of the role that the sharer does not hold, sorted. */
    static List<String> missing(Collection<String> role, Collection<HeldPermission> held) {
        return role.stream()
                .filter(permission -> !INERT.contains(permission))
                .filter(permission -> !holds(held, permission))
                .distinct()
                .sorted()
                .toList();
    }

    /**
     * The instant after which the sharer no longer holds one of what they draw on: the right to share and the
     * permissions of the role. Each counts with its latest end; {@code null} when none of them ends.
     */
    static Instant latestEnd(String grant, Collection<String> role, Collection<HeldPermission> held) {
        Instant limit = null;
        List<String> drawn = java.util.stream.Stream.concat(java.util.stream.Stream.of(grant),
                role.stream().filter(permission -> !INERT.contains(permission))).toList();
        for (String wanted : drawn) {
            List<HeldPermission> covering = held.stream().filter(h -> covers(h.permission(), wanted)).toList();
            if (covering.stream().anyMatch(h -> h.expiresAt() == null)) {
                continue;
            }
            Instant end = covering.stream().map(HeldPermission::expiresAt).filter(Objects::nonNull)
                    .max(Instant::compareTo).orElse(Instant.MIN);
            if (limit == null || end.isBefore(limit)) {
                limit = end;
            }
        }
        return limit;
    }
}
