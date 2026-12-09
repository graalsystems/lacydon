package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.adapter.DatabaseRepositoryAdapter;
import graal.systems.meta.adapter.FieldRepositoryAdapter;
import graal.systems.meta.adapter.LayerRepositoryAdapter;
import graal.systems.meta.adapter.TableRepositoryAdapter;
import graal.systems.meta.port.MetaManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Le catalogue de graal : couches, bases, tables, champs.
 *
 * <h2>RBAC (2026-09-30, revue du 28/09 §1.6)</h2>
 * <p>Ce gestionnaire n'appelait JAMAIS {@code rbacService} : tout jeton valide d'un locataire lisait,
 * créait et supprimait tout son catalogue. La ressource protégée est désormais la COUCHE
 * ({@code catalog/<id de la couche>}) ; bases, tables et champs héritent du droit sur leur couche :</p>
 * <ul>
 *   <li>lire : {@code /catalog/read} sur la couche (le rôle Catalog Reader l'accorde sur tout le locataire ; le Tenant Member ne l'a plus depuis le 2026-10-02) ;</li>
 *   <li>créer une couche : {@code /catalog/create} sur le locataire ; le créateur reçoit
 *       {@code Catalog Owner} sur la couche ;</li>
 *   <li>créer, modifier, supprimer une base, une table, un champ, ou modifier la couche :
 *       {@code /catalog/edit} sur la couche ;</li>
 *   <li>supprimer une couche : {@code /catalog/delete} sur la couche.</li>
 * </ul>
 * <p>Une affectation au niveau du LOCATAIRE vaut pour toutes ses couches (requête de permissions,
 * {@code resource_type = 'tenant'}). L'isolation entre locataires vient de la chaîne de sécurité
 * (jeton d'un autre realm refusé) ET des requêtes, toutes filtrées par {@code tenant_id}.</p>
 * <p>Une lecture n'écrit jamais (2026-10-19) : la couche et la base {@code default} ne sont plus créées à
 * la première lecture.</p>
 *
 * <h2>Gouvernance (2026-10-19)</h2>
 * <p>Propriétaire, stewards, tags, termes de glossaire, certification d'une table ; classification, tags et
 * termes d'un champ : validés par {@link CatalogGovernance} à chaque écriture, sous {@code /catalog/edit}
 * de la couche, APRÈS le contrôle de droit.</p>
 *
 * <h2>Mises à jour (revue sécurité du 2026-10-02, point 4)</h2>
 * <p>Les {@code update*} reçoivent l'objet APRÈS application du JSON Patch du client. Un
 * {@code {"op":"replace","path":"/id",…}} faisait écrire une AUTRE ressource que celle dont le droit
 * venait d'être vérifié (une autre couche du locataire, notamment). Chaque {@code update*} remet donc
 * l'identifiant et la date de création de l'ancienne ressource sur la nouvelle, AVANT l'écriture.
 * Le périmètre de propriété (locataire, couche, base, table parentes) ne vient pas de l'objet patché
 * mais des arguments du chemin, déjà résolus : un patch ne peut pas le toucher. Restaurer plutôt que
 * refuser en 400 : un filtre de chemins JSON Patch se contourne ({@code copy}/{@code move} avec
 * {@code from}, remplacement de la racine {@code ""}, échappements {@code ~1}) ; la restauration,
 * elle, tient quelle que soit la forme du patch, et vaut aussi pour les appelants hors REST.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class MetaManager implements MetaManagerInputPort {

    public static final String DEFAULT = "default";
    private final LayerRepositoryAdapter layerRepositoryAdapter;
    private final DatabaseRepositoryAdapter databaseRepositoryAdapter;
    private final TableRepositoryAdapter tableRepositoryAdapter;
    private final FieldRepositoryAdapter fieldRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final RbacService rbacService;
    private final graal.systems.meta.adapter.GlossaryRepositoryAdapter glossaryRepositoryAdapter;

    /**
     * Le travail n'est CONSTRUIT qu'une fois le droit accordé ({@code Mono.defer}) : un adaptateur
     * qui agit dès l'appel (et non à l'abonnement) ne doit rien faire pour un appelant refusé.
     */
    private <T> Mono<T> onLayer(Tenant tenant, Layer layer, String permission, Supplier<Mono<T>> work) {
        return this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, layer.getId(), permission, Mono.defer(work));
    }

    private <T> Flux<T> onLayerMany(Tenant tenant, Layer layer, String permission, Supplier<Flux<T>> work) {
        return this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, layer.getId(), permission, Flux.defer(work));
    }

    @Override
    public Flux<Table> findTables(Tenant tenant, Layer layer, Database database) {
        return onLayerMany(tenant, layer, CommonActions.CATALOG_READ, () -> this.tableRepositoryAdapter.findTables(tenant, layer, database));
    }

    @Override
    public Mono<Table> findTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName) {
        return onLayer(tenant, layer, CommonActions.CATALOG_READ, () -> this.tableRepositoryAdapter.findTableByIdOrName(tenant, layer, database, idOrName));
    }

    @Override
    public Mono<Table> createTable(Tenant tenant, Layer layer, Database database, Table table) {
        Instant now = this.instantFactory.now();
        table.setCreated(now);
        table.setUpdated(now);
        table.setId(UUID.randomUUID().toString());
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> CatalogGovernance.table(this.glossaryRepositoryAdapter, tenant, null, table, now)
                .flatMap(t -> this.tableRepositoryAdapter.createTable(tenant, layer, database, t)));
    }

    @Override
    public Mono<Table> updateTable(Tenant tenant, Layer layer, Database database, Table oldTable, Table newTable) {
        newTable.setId(oldTable.getId());
        newTable.setCreated(oldTable.getCreated());
        newTable.setUpdated(this.instantFactory.now());
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> CatalogGovernance.table(this.glossaryRepositoryAdapter, tenant, oldTable, newTable,
                        newTable.getUpdated())
                .flatMap(t -> this.tableRepositoryAdapter.updateTable(tenant, layer, database, t)));
    }

    @Override
    public Mono<Table> deleteTableByIdOrName(Tenant tenant, Layer layer, Database database, String tableId) {
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> this.findTableByIdOrName(tenant, layer, database, tableId)
                .flatMap(t -> this.tableRepositoryAdapter.deleteTableByIdOrName(tenant, layer, database, t.getId())
                        .thenReturn(t)));
    }

    @Override
    public Flux<Layer> findLayers(Tenant tenant) {
        // Une liste ne refuse pas : elle ne montre que les couches lisibles.
        return this.layerRepositoryAdapter.findLayers(tenant)
                .filterWhen(l -> this.rbacService.hasPermission(tenant, CommonActions.CATALOG, l.getId(), CommonActions.CATALOG_READ));
    }

    @Override
    public Mono<Layer> findLayerByIdOrName(Tenant tenant, String idOrName) {
        // Une LECTURE n'écrit plus (2026-10-19) : la couche « default » était créée à la première lecture de
        // /layers/default, sous /catalog/create de l'appelant — un GET qui pouvait écrire. Aucun appelant
        // de graal ne s'en servait (console, MCP, seed, ponts : relu le 2026-10-19) ; elle se crée par POST.
        return this.layerRepositoryAdapter.findLayerByIdOrName(tenant, idOrName)
                .flatMap(l -> onLayer(tenant, l, CommonActions.CATALOG_READ, () -> Mono.just(l)));
    }

    /**
     * Les noms techniques des couches que la PLATEFORME tient (revue de sécurité du 2026-10-20) :
     * {@code iceberg} (synchronisation avec le catalogue technique, {@code CatalogSyncManager}) et
     * {@code lineage} (jeux écrits par les runs, {@code LineageManager}). La synchronisation et le lignage
     * ADOPTENT la couche de ce nom technique : une couche créée par un utilisateur sous ce nom recevait
     * les tables du moteur (et ses droits à lui). Seul un appel de la plateforme (pont {@code InternalCall},
     * administrateur de la plateforme) les crée ; tout autre appelant reçoit 400 {@code LAYER_NAME_RESERVED}.
     * Le nom technique d'une couche ne se modifie pas ({@code updateLayer} ne l'écrit pas).
     */
    public static final java.util.Set<String> RESERVED_LAYERS = java.util.Set.of("iceberg", "lineage", "hive");

    static boolean reserved(String technicalName) {
        return technicalName != null && RESERVED_LAYERS.contains(technicalName.strip().toLowerCase(java.util.Locale.ROOT));
    }

    @Override
    public Mono<Layer> createLayer(Tenant tenant, Layer layer) {
        Instant now = this.instantFactory.now();
        layer.setCreated(now);
        layer.setUpdated(now);
        layer.setId(UUID.randomUUID().toString());
        // Le droit d'abord, puis le nom (le corps n'est jugé qu'une fois le droit accordé).
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.CATALOG_CREATE,
                Mono.defer(() -> !reserved(layer.getTechnicalName()) ? Mono.just(true) : this.rbacService.isPlatformAdministrator())
                        .flatMap(allowed -> allowed ? Mono.defer(() -> this.layerRepositoryAdapter.createLayer(tenant, layer))
                                : Mono.<Layer>error(StandardErrorCodes.LAYER_NAME_RESERVED.wrapAsException(layer.getTechnicalName())))
                        .flatMap(l -> this.rbacService.isPlatformAdministrator().flatMap(platform -> platform
                                // Un appel de la plateforme (pont InternalCall, synchronisation) n'a personne à qui
                                // affecter le rôle : c'est attendu, et dit comme tel.
                                ? Mono.fromRunnable(() -> log.info("Couche {} créée par la plateforme : pas de Catalog Owner à affecter", l.getId()))
                                : this.rbacService.assignForCurrentUser(tenant, CommonRoles.CATALOG_OWNER, CommonActions.CATALOG, l.getId())
                                // Un vrai échec n'est plus avalé en DEBUG (2026-10-19) : la couche existe sans
                                // propriétaire, et seul un administrateur pourra la gérer — ERROR.
                                .onErrorResume(e -> {
                                    log.error("Catalog Owner NON affecté sur la couche {} du locataire {} : la couche n'a pas de propriétaire",
                                            l.getId(), tenant.getId(), e);
                                    return Mono.empty();
                                })).thenReturn(l)));
    }

    @Override
    public Mono<Layer> updateLayer(Tenant tenant, Layer oldLayer, Layer newLayer) {
        newLayer.setId(oldLayer.getId());
        newLayer.setCreated(oldLayer.getCreated());
        newLayer.setUpdated(this.instantFactory.now());
        return onLayer(tenant, oldLayer, CommonActions.CATALOG_EDIT, () -> (this.layerRepositoryAdapter.updateLayer(tenant, newLayer)));
    }

    @Override
    public Mono<Layer> deleteLayerByIdOrName(Tenant tenant, String layerId) {
        return this.layerRepositoryAdapter.findLayerByIdOrName(tenant, layerId)
                .flatMap(t -> onLayer(tenant, t, CommonActions.CATALOG_DELETE,
                        () -> this.layerRepositoryAdapter.deleteLayerByIdOrName(tenant, t.getId()).thenReturn(t)))
                // Dette 17 : les affectations portées par la ressource partent avec elle.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.CATALOG, deleted.getId()).thenReturn(deleted));
    }

    @Override
    public Flux<Database> findDatabases(Tenant tenant, Layer layer) {
        return onLayerMany(tenant, layer, CommonActions.CATALOG_READ, () -> this.databaseRepositoryAdapter.findDatabases(tenant, layer));
    }

    @Override
    public Mono<Database> findDatabaseByIdOrName(Tenant tenant, Layer layer, String idOrName) {
        // Comme pour la couche : la base « default » n'est plus créée par une lecture (2026-10-19).
        return onLayer(tenant, layer, CommonActions.CATALOG_READ, () -> this.databaseRepositoryAdapter.findDatabaseByIdOrName(tenant, layer, idOrName));
    }

    @Override
    public Mono<Database> createDatabase(Tenant tenant, Layer layer, Database database) {
        Instant now = this.instantFactory.now();
        database.setCreated(now);
        database.setUpdated(now);
        database.setId(UUID.randomUUID().toString());
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> (this.databaseRepositoryAdapter.createDatabase(tenant, layer, database)));
    }

    @Override
    public Mono<Database> updateDatabase(Tenant tenant, Layer layer, Database oldDatabase, Database newDatabase) {
        newDatabase.setId(oldDatabase.getId());
        newDatabase.setCreated(oldDatabase.getCreated());
        newDatabase.setUpdated(this.instantFactory.now());
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> (this.databaseRepositoryAdapter.updateDatabase(tenant, layer, newDatabase)));
    }

    @Override
    public Mono<Database> deleteDatabaseByIdOrName(Tenant tenant, Layer layer, String databaseId) {
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> this.databaseRepositoryAdapter.findDatabaseByIdOrName(tenant, layer, databaseId)
                .flatMap(t -> this.databaseRepositoryAdapter.deleteDatabaseById(tenant, layer, t.getId())
                        .thenReturn(t)));
    }

    @Override
    public Flux<Field> findFields(Tenant tenant, Layer layer, Database database, Table table) {
        return onLayerMany(tenant, layer, CommonActions.CATALOG_READ, () -> this.fieldRepositoryAdapter.findFields(tenant, layer, database, table));
    }

    @Override
    public Mono<Field> findFieldByIdOrName(Tenant tenant, Layer layer, Database database, Table table, String idOrName) {
        return onLayer(tenant, layer, CommonActions.CATALOG_READ, () -> this.fieldRepositoryAdapter.findFieldByIdOrName(tenant, layer, database, table, idOrName));
    }

    @Override
    public Mono<Field> createField(Tenant tenant, Layer layer, Database database, Table table, Field field) {
        Instant now = this.instantFactory.now();
        field.setCreated(now);
        field.setUpdated(now);
        field.setId(UUID.randomUUID().toString());
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> CatalogGovernance.field(this.glossaryRepositoryAdapter, tenant, null, field)
                .flatMap(f -> this.fieldRepositoryAdapter.createField(tenant, layer, database, table, f)));
    }

    @Override
    public Mono<Field> updateField(Tenant tenant, Layer layer, Database database, Table table, Field oldField, Field newField) {
        newField.setId(oldField.getId());
        newField.setCreated(oldField.getCreated());
        newField.setUpdated(this.instantFactory.now());
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> CatalogGovernance.field(this.glossaryRepositoryAdapter, tenant, oldField, newField)
                .flatMap(f -> this.fieldRepositoryAdapter.updateField(tenant, layer, database, table, f)));
    }

    @Override
    public Mono<Field> deleteFieldByIdOrName(Tenant tenant, Layer layer, Database database, Table table, String fieldId) {
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> this.fieldRepositoryAdapter.findFieldByIdOrName(tenant, layer, database, table, fieldId)
                .flatMap(t -> this.fieldRepositoryAdapter.deleteFieldByIdOrName(tenant, layer, database, table, fieldId)
                        .thenReturn(t)));
    }

    /**
     * F5.3 (lot L07), refaite le 2026-10-19 : la recherche du catalogue. Une table n'est rendue que si
     * l'appelant lit sa couche ({@code /catalog/read}) — et ce filtre est appliqué AVANT la limite : les
     * couches lisibles entrent dans la requête SQL. Avant, la base rendait {@code limit} tables puis le
     * domaine retirait les illisibles : un lecteur à droits partiels recevait une liste tronquée en silence.
     */
    @Override
    public Flux<graal.systems.meta.TableSearchResult> searchTables(Tenant tenant, graal.systems.meta.TableSearchQuery query, int limit) {
        int bounded = Math.min(Math.max(limit, 1), 200);
        return readableLayerIds(tenant).flatMapMany(ids -> this.tableRepositoryAdapter.searchTables(tenant, query.withReadableLayers(ids), bounded));
    }

    @Override
    public Mono<graal.systems.meta.TableSearchFacets> findTableFacets(Tenant tenant, graal.systems.meta.TableSearchQuery query) {
        return readableLayerIds(tenant).flatMap(ids -> this.tableRepositoryAdapter.facets(tenant, query.withReadableLayers(ids)));
    }

    /** Les couches que l'appelant lit : le même filtre que {@code GET /layers}. */
    private Mono<java.util.List<String>> readableLayerIds(Tenant tenant) {
        return findLayers(tenant).map(Layer::getId).collectList();
    }
}
