package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.reactive.Blocking;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.TenantSchemas;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Optional;

/**
 * Iceberg table purges as seen by graal-api (ADR 0117, #446): who can request one, where the
 * table to purge is, and the queuing. The work itself: {@link IcebergPurgeWorker} and {@link
 * IcebergTablePurger}.
 *
 * <h2>A tenant's rule</h2>
 * <p>Tenant metadata {@value #POLICY_KEY} (set by the PLATFORM administrator, like all
 * tenant metadata), otherwise {@code graal.iceberg.purge.default-policy}:</p>
 * <ul>
 *   <li>{@code allowed}: whoever has the permission to delete the table ({@code /catalog/delete}, which
 *     Polaris checks)
 *       can also erase its files;</li>
 *   <li>{@code admins}: a {@code DROP … PURGE} is only accepted from a tenant administrator
 *       ({@code /tenant/admin}) or a platform one; others get 403. A DROP without purge remains allowed.
 *       An unknown value counts as {@code admins} (we close, and say so in the log).</li>
 * </ul>
 * <p>The purge requested by a dedicated warehouse's engine ({@code replace} output of a SQL job, composed by
 * graal-api, which checked the launcher's {@code /catalog/delete}) is not subject to the rule: graal-api is
 * the one
 * ordering it. Like every purge, it goes through the bounded queue.</p>
 */
@Slf4j
public class IcebergTablePurges implements graal.systems.system.adapter.IcebergTableDropAdapter {

    /** The tenant metadata that carries its rule. */
    public static final String POLICY_KEY = "iceberg-table-purge";

    /** Where a dropped table has its files: re-read from Polaris BEFORE the deletion. */
    public record Target(String namespace, String table, String metadataLocation, String location) {
        String display() {
            return this.namespace.replace(PolarisClient.NS_SEP, ".") + "." + this.table;
        }
    }

    private final PolarisCatalog catalog;
    private final IcebergPurgeStore store;
    private final RbacService rbac;
    private final IcebergPurgeSettings settings;

    public IcebergTablePurges(PolarisCatalog catalog, IcebergPurgeStore store, RbacService rbac, IcebergPurgeSettings settings) {
        this.catalog = catalog;
        this.store = store;
        this.rbac = rbac;
        this.settings = settings;
    }

    public IcebergPurgeSettings settings() {
        return this.settings;
    }

    /** The tenant's rule. */
    IcebergPurgeSettings.Policy policyOf(Tenant tenant) {
        Object value = tenant == null || tenant.getMetadata() == null ? null : tenant.getMetadata().any().get(POLICY_KEY);
        if (value == null || StringUtils.isBlank(value.toString())) {
            return this.settings.defaultPolicy();
        }
        try {
            return IcebergPurgeSettings.Policy.parse(value.toString());
        } catch (IllegalArgumentException e) {
            log.warn("Iceberg purge: metadata {}={} of tenant {} unknown, treated as 'admins'", POLICY_KEY, value,
                    tenant.getId());
            return IcebergPurgeSettings.Policy.ADMINS;
        }
    }

    /**
     * May the CURRENT caller (Reactor context: the run identity) request a purge in this tenant?
     * Always true under {@code allowed}; under {@code admins}, {@code /tenant/admin} on the tenant.
     */
    public Mono<Boolean> mayPurge(Tenant tenant) {
        if (policyOf(tenant) == IcebergPurgeSettings.Policy.ALLOWED) {
            return Mono.just(true);
        }
        Scope admin = new Scope();
        admin.setType(CommonActions.TENANT);
        admin.setId(tenant.getId());
        admin.setPermission(CommonActions.TENANT_ADMIN);
        return this.rbac.hasPermission(tenant, admin).defaultIfEmpty(false);
    }

    /**
     * The table {@code namespace.table} as Polaris points to it, read under graal-api's administration account
     * (no vended credential). Empty if it does not exist, or if the namespace is not the tenant's.
     */
    public Mono<Optional<Target>> locate(String tenantId, String namespace, String table) {
        String root = StringUtils.substringBefore(namespace, PolarisClient.NS_SEP);
        if (!TenantSchemas.of(tenantId).equals(root) || StringUtils.isBlank(table)) {
            return Mono.just(Optional.empty());
        }
        return Blocking.call(() -> this.catalog.client().loadTable(namespace, table)
                .map(loaded -> target(namespace, table, loaded)));
    }

    private static Target target(String namespace, String table, JsonNode loaded) {
        String metadataLocation = StringUtils.trimToNull(loaded.path("metadata-location").asString(""));
        String location = StringUtils.trimToNull(loaded.path("metadata").path("location").asString(""));
        return metadataLocation == null || location == null ? null : new Target(namespace, table, metadataLocation, location);
    }

    /** Queues the purge of {@code target} (after the DROP succeeded). */
    public Mono<String> enqueue(String tenantId, Target target, String requestedBy) {
        return this.store.enqueue(tenantId, target.display(), target.metadataLocation(), target.location(), requestedBy, Instant.now())
                .doOnNext(id -> log.info("Iceberg purge: {} of tenant {} queued ({}, requested by {})", target.display(), tenantId,
                        id, requestedBy));
    }

    // ── Adapter port (`replace` output of a SQL job on the platform's Trino) ───────────────────────

    @Override
    public boolean handlesDrops() {
        return this.catalog.enabled() && this.catalog.rest();
    }

    @Override
    public Mono<Void> dropTable(Tenant tenant, String table, String requestedBy) {
        String ns = TenantSchemas.of(tenant);
        return locate(tenant.getId(), ns, table)
                .flatMap(found -> Blocking.call(() -> {
                    this.catalog.client().dropTable(ns, table);
                    return found;
                }))
                .flatMap(found -> found.map(t -> enqueue(tenant.getId(), t, requestedBy).then()).orElse(Mono.empty()));
    }
}
