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

/**
 * F9.11 (2026-10-10): the theme of the login page of a tenant's Keycloak realm — the white
 * label on the identity server side, set by {@code PATCH /style} ({@code login_theme}).
 */
public interface RealmThemeAdapter {

    /** Sets {@code theme} as the login (and email) theme of the tenant's realm. */
    Mono<Void> applyLoginTheme(Tenant tenant, String theme);

    /**
     * F9.11 (2026-10-11): the console client of the realm accepts {@code newDomain} as redirect
     * and web origin ({@code https://<domain>/*}), and no longer accepts {@code oldDomain} (either one
     * can be null).
     */
    Mono<Void> applyCustomDomain(Tenant tenant, String oldDomain, String newDomain);
}
