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
import graal.systems.system.TenantSchemas;
import graal.systems.system.adapter.TenantLakeAdapter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.concurrent.Callable;

/**
 * What a deleted tenant leaves in the lake (ADR 0117, addendum): one row of the purge queue for all its files, then the
 * rows of the JDBC catalog and what Polaris holds. The row goes first: an interrupted removal leaves catalog entries
 * that a new call removes, never files that nothing remembers.
 */
@Slf4j
public class IcebergTenantLake implements TenantLakeAdapter {

    static final String REQUESTED_BY = "tenant deletion";

    private final PolarisCatalog polaris;
    private final IcebergCatalogs catalogs;
    private final IcebergPurgeStore store;
    private final IcebergTablePurger files;
    private final LakeStorage storage;
    private final boolean purgeEnabled;

    /** {@code files}: {@code null} without a storage account. */
    public IcebergTenantLake(PolarisCatalog polaris, IcebergCatalogs catalogs, IcebergPurgeStore store,
                             IcebergTablePurger files, LakeStorage storage, boolean purgeEnabled) {
        this.polaris = polaris;
        this.catalogs = catalogs;
        this.store = store;
        this.files = files;
        this.storage = storage;
        this.purgeEnabled = purgeEnabled;
    }

    /** What a source knows of the tenant's lake: nothing, something, or it could not answer. */
    private enum Holds {
        NO, YES, UNKNOWN, UNREACHABLE
    }

    @Override
    public Mono<Void> forget(Tenant tenant) {
        if (!this.polaris.enabled() && !this.catalogs.enabled()) {
            log.debug("Tenant {}: no lake on this installation", tenant.getId());
            return Mono.empty();
        }
        String id = tenant.getId();
        if (StringUtils.isBlank(id)) {
            return Mono.error(new IllegalArgumentException("no tenant id"));
        }
        String ns = TenantSchemas.of(id);
        Instant requestedAt = Instant.now();
        // The chart always gives an address for the JDBC catalog; an installation born with Polaris has no account for it.
        boolean jdbcCatalog = this.catalogs.enabled() && (!this.polaris.rest() || this.catalogs.hasAccount());
        return Mono.zip(
                        holds(id, "JDBC catalog", jdbcCatalog, () -> this.catalogs.holdsNamespace(ns)),
                        holds(id, "Polaris", this.polaris.enabled(), () -> this.polaris.holdsTenant(id)),
                        holds(id, "object storage", this.files != null, () -> this.files.hasFiles(id)))
                .flatMap(found -> {
                    boolean anything = found.getT1() != Holds.NO || found.getT2() != Holds.NO || found.getT3() != Holds.NO;
                    Mono<Void> queue = anything ? queue(id, requestedAt) : Mono.empty();
                    Mono<Void> jdbc = found.getT1() == Holds.NO ? Mono.empty() : forgetRows(id, ns);
                    Mono<Void> catalog = switch (found.getT2()) {
                        case NO -> Mono.empty();
                        case UNREACHABLE -> Mono.fromRunnable(() -> remains(id, ns, "Polaris does not answer"));
                        case YES, UNKNOWN -> removeFromPolaris(id, ns);
                    };
                    return queue.then(jdbc).then(catalog);
                });
    }

    private static Mono<Holds> holds(String tenantId, String source, boolean asked, Callable<Boolean> question) {
        if (!asked) {
            return Mono.just(Holds.NO);
        }
        return Blocking.call(question)
                .map(yes -> yes ? Holds.YES : Holds.NO)
                .onErrorResume(e -> {
                    if (e instanceof PolarisClient.PolarisException p && p.status() == 503) {
                        log.debug("Tenant {}: {} does not answer ({})", tenantId, source, e.getMessage());
                        return Mono.just(Holds.UNREACHABLE);
                    }
                    log.warn("Tenant {}: lake unreadable in {} ({})", tenantId, source, e.toString());
                    return Mono.just(Holds.UNKNOWN);
                });
    }

    /** ONE row for every file of the tenant: the worker erases them at its capped rate. */
    private Mono<Void> queue(String tenantId, Instant requestedAt) {
        if (StringUtils.isBlank(this.storage.bucket())) {
            log.error("Tenant {}: files of the lake not removed, no bucket is configured for it", tenantId);
            return Mono.empty();
        }
        String location = this.storage.tenantLocation(tenantId);
        return this.store.enqueue(tenantId, IcebergPurgeStore.WHOLE_TENANT, location, location, REQUESTED_BY, requestedAt)
                .doOnNext(row -> {
                    if (this.files == null) {
                        log.warn("Tenant {}: files of the lake not removed, they remain under {}: no storage account "
                                + "(GRAAL_ICEBERG_POLARIS_S3_* or GRAAL_ICEBERG_S3_*; with the chart, the keys POLARIS_S3_* or TRINO_S3_* of "
                                + "the application's Secret); request {} stays queued in s_system.iceberg_table_purge", tenantId, location, row);
                    } else if (!this.purgeEnabled) {
                        log.warn("Tenant {}: files of the lake not removed, they remain under {}: graal.iceberg.purge.enabled is false; "
                                + "request {} stays queued in s_system.iceberg_table_purge", tenantId, location, row);
                    } else {
                        log.info("Tenant {}: files of the lake under {} queued for erasure ({}, those written before {})", tenantId,
                                location, row, requestedAt);
                    }
                })
                .then()
                .onErrorResume(e -> {
                    log.error("Tenant {}: files of the lake not removed, they remain under {} (not queued)", tenantId, location, e);
                    return Mono.empty();
                });
    }

    private Mono<Void> forgetRows(String tenantId, String ns) {
        return Blocking.call(() -> this.catalogs.forgetNamespace(ns))
                .doOnNext(n -> {
                    if (n > 0) {
                        log.info("Tenant {}: {} row(s) of the JDBC catalog removed (namespace {})", tenantId, n, ns);
                    }
                })
                .onErrorResume(e -> {
                    log.error("Tenant {}: rows of the JDBC catalog not removed, those of namespace {} remain", tenantId, ns, e);
                    return Mono.empty();
                })
                .then();
    }

    private Mono<Void> removeFromPolaris(String tenantId, String ns) {
        return Blocking.call(() -> this.polaris.removeTenant(tenantId))
                .doOnNext(r -> {
                    if (!r.empty()) {
                        log.info("Tenant {}: removed from Polaris: {} principal(s), {} table(s), {} view(s), {} namespace(s), "
                                        + "{} role(s); {} refused", tenantId, r.principals(), r.tables(), r.views(), r.namespaces(),
                                r.roles(), r.refused());
                    }
                })
                .onErrorResume(e -> {
                    remains(tenantId, ns, e.getMessage());
                    return Mono.empty();
                })
                .then();
    }

    private static void remains(String tenantId, String ns, String why) {
        log.error("Tenant {}: lake catalog not removed, what is left of it remains in Polaris: principals {}{}*, namespace {} "
                + "and its tables, roles {}__* ({})", tenantId, tenantId, IcebergOidcIssuer.SEP, ns, ns, why);
    }
}
