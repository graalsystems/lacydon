package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

/**
 * The identity provider of a tenant, as the managed KDC sees it (lot KG2c): which users holding a Kerberos principal no
 * longer exist there (deleted from Keycloak). Only an ANSWER of the provider counts: a provider that does not answer, or
 * whose realm is not found, is an error — never « every user is gone ».
 */
public interface KerberosUserDirectoryAdapter {

    /** The subjects among {@code subjects} that the realm of the tenant does not know any more. */
    Mono<Set<String>> missingUsers(Tenant tenant, Collection<String> subjects);

    /**
     * An account of the realm of the tenant, as the provider holds it (revue de DK1, 2026-12-06): its user name — the
     * {@code preferred_username} of its tokens, never the user name of graal's local record, which a PATCH may change —,
     * whether it is enabled, and whether it is the account a PLATFORM administrator gets in the realm through the broker
     * {@code admin} (never a person of the tenant).
     */
    record Account(String username, boolean enabled, boolean platformAdministrator) {
    }

    /**
     * The accounts of {@code subjects} in the realm of the tenant (a subject unknown to the realm is absent from the map).
     * The realm is read first: a realm that does not answer, or is not found, is an error.
     */
    Mono<Map<String, Account>> accounts(Tenant tenant, Collection<String> subjects);
}
