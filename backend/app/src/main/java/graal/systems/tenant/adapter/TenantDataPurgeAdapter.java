package graal.systems.tenant.adapter;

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
 * What must be erased ELSEWHERE when a tenant disappears.
 *
 * <h2>The defect this port closes</h2>
 * <p>Deleting a tenant deleted its Keycloak realm, its buckets and its
 * {@code s_tenant.tenant} row — and left all its IAM rows behind. Measured on 2026-09-26:
 * three tenants deleted, three orphaned {@code s_iam.user}.</p>
 *
 * <p>It is not only a leak of rows. Tenant IDs are REUSED — the
 * rehearsal of a demonstration recreates {@code energie-demo} every time. The new tenant
 * then inherits the users of the old one: rows whose {@code remote_user_id} designates a
 * destroyed Keycloak account. Everything that requires a real login then fails with
 * {@code invalid_grant — Invalid user credentials}, and nothing says why: on the API side
 * the user exists. This is exactly what made the demonstration seed fail.</p>
 *
 * <h2>Why a port, and not a direct call</h2>
 * <p>{@code tenant/domain} does not depend on {@code iam}, and must not start to depend on it:
 * the direction of the arrows is what made the collapse possible. The implementation lives in the
 * assembly module ({@code app}), the only place that sees both — same form as
 * {@code graal.systems.app.bridge.TenantRegistryBridges}.</p>
 *
 * <p>It is <strong>optional</strong>: without an implementation, deletion behaves as
 * before. This is what makes it possible to plug it in without touching the modules' tests.</p>
 */
public interface TenantDataPurgeAdapter {

    /**
     * Erases the tenant data carried by the other modules. Must NEVER fail the
     * tenant's deletion: the caller logs and continues.
     */
    Mono<Void> purge(Tenant tenant);
}
