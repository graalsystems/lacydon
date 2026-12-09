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
 * Les purges de tables Iceberg vues de graal-api (ADR 0117, #446) : qui peut en demander une, où est la table à
 * purger, et la mise en file. Le travail lui-même : {@link IcebergPurgeWorker} et {@link IcebergTablePurger}.
 *
 * <h2>La règle d'un locataire</h2>
 * <p>Métadonnée {@value #POLICY_KEY} du locataire (posée par l'administrateur de la PLATEFORME, comme toute
 * métadonnée de locataire), sinon {@code graal.iceberg.purge.default-policy} :</p>
 * <ul>
 *   <li>{@code allowed} : quiconque a le droit de supprimer la table ({@code /catalog/delete}, que Polaris vérifie)
 *       peut aussi en effacer les fichiers ;</li>
 *   <li>{@code admins} : un {@code DROP … PURGE} n'est accepté que d'un administrateur du locataire
 *       ({@code /tenant/admin}) ou de la plateforme ; les autres reçoivent 403. Un DROP sans purge reste permis.
 *       Une valeur inconnue vaut {@code admins} (on ferme, et on le dit au journal).</li>
 * </ul>
 * <p>La purge demandée par le moteur d'un entrepôt dédié (sortie {@code replace} d'un job SQL, composée par
 * graal-api qui a vérifié {@code /catalog/delete} du lanceur) n'est pas soumise à la règle : c'est graal-api qui
 * l'ordonne. Elle passe, comme toute purge, par la file bornée.</p>
 */
@Slf4j
public class IcebergTablePurges implements graal.systems.system.adapter.IcebergTableDropAdapter {

    /** La métadonnée de locataire qui porte sa règle. */
    public static final String POLICY_KEY = "iceberg-table-purge";

    /** Où une table supprimée a ses fichiers : relu dans Polaris AVANT la suppression. */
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

    /** La règle du locataire. */
    IcebergPurgeSettings.Policy policyOf(Tenant tenant) {
        Object value = tenant == null || tenant.getMetadata() == null ? null : tenant.getMetadata().any().get(POLICY_KEY);
        if (value == null || StringUtils.isBlank(value.toString())) {
            return this.settings.defaultPolicy();
        }
        try {
            return IcebergPurgeSettings.Policy.parse(value.toString());
        } catch (IllegalArgumentException e) {
            log.warn("Purge Iceberg : métadonnée {}={} du locataire {} inconnue, traitée comme « admins »", POLICY_KEY, value,
                    tenant.getId());
            return IcebergPurgeSettings.Policy.ADMINS;
        }
    }

    /**
     * L'appelant COURANT (contexte Reactor : l'identité du run) peut-il demander une purge dans ce locataire ?
     * Toujours vrai sous {@code allowed} ; sous {@code admins}, {@code /tenant/admin} sur le locataire.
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
     * La table {@code namespace.table} telle que Polaris la pointe, lue sous le compte d'administration de graal-api
     * (aucun identifiant vendu). Vide si elle n'existe pas, ou si le namespace n'est pas celui du locataire.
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

    /** Met la purge de {@code target} en file (après le DROP réussi). */
    public Mono<String> enqueue(String tenantId, Target target, String requestedBy) {
        return this.store.enqueue(tenantId, target.display(), target.metadataLocation(), target.location(), requestedBy, Instant.now())
                .doOnNext(id -> log.info("Purge Iceberg : {} du locataire {} en file ({}, demandée par {})", target.display(), tenantId,
                        id, requestedBy));
    }

    // ── Port des adaptateurs (sortie `replace` d'un job SQL sur le Trino de la plateforme) ─────────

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
