package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Database;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Layer;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.catalog.TablePreview;
import graal.systems.core.catalog.TableSnapshot;
import graal.systems.core.catalog.TableStatistics;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.adapter.TablePreviewAdapter;
import graal.systems.meta.adapter.TechnicalCatalogAdapter;
import graal.systems.meta.port.TableInsightsInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * Ce que le MOTEUR sait d'une table du catalogue (2026-10-19) : son historique (snapshots Iceberg), ses
 * statistiques (métadonnées Iceberg), un aperçu de ses lignes (Trino de la plateforme), ses usages
 * (déclarés, 501 jusqu'à l'event listener Trino).
 *
 * <p>Droit : {@code /catalog/read} sur la couche, revérifié ici (le handler l'a déjà obtenu en lisant la
 * table) ; l'aperçu exige EN PLUS {@code /datawarehouse/read} sur l'entrepôt trino, vérifié par le port
 * de requête de {@code system} sous l'identité de l'appelant. Les statistiques rendent les compteurs à tout
 * lecteur du catalogue, mais le min et le max des colonnes (des VALEURS de la table) seulement à qui a ce
 * même droit (revue de sécurité du 2026-10-20) ; sinon ils sont absents.</p>
 *
 * <p>La table doit porter une référence moteur — posée par la synchronisation, jamais par un client
 * ({@link CatalogGovernance}) — dans le namespace DU LOCATAIRE ; sinon 400 {@code TABLE_WITHOUT_ENGINE}.
 * Le moteur ne la connaît plus : 404.</p>
 */
@Service
public class TableInsightsManager implements TableInsightsInputPort {

    static final int MAX_SNAPSHOTS = 500;
    static final int MAX_PREVIEW = 100;

    private final ObjectProvider<TechnicalCatalogAdapter> technical;
    private final ObjectProvider<TablePreviewAdapter> previews;
    private final RbacService rbacService;

    public TableInsightsManager(ObjectProvider<TechnicalCatalogAdapter> technical, ObjectProvider<TablePreviewAdapter> previews,
                                RbacService rbacService) {
        this.technical = technical;
        this.previews = previews;
        this.rbacService = rbacService;
    }

    private TechnicalCatalogAdapter technical() {
        return this.technical.getIfAvailable(() -> TechnicalCatalogAdapter.NONE);
    }

    /** La référence moteur de la table, dans le namespace du locataire ; l'erreur nommée sinon. */
    private Mono<TableEngine> engine(Tenant tenant, Layer layer, Table table) {
        return this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, layer.getId(), CommonActions.CATALOG_READ, Mono.defer(() -> {
            TableEngine engine = table.getEngine();
            if (engine == null) {
                return Mono.error(StandardErrorCodes.TABLE_WITHOUT_ENGINE.wrapAsException(table.getTechnicalName()));
            }
            TechnicalCatalogAdapter tech = technical();
            if (!tech.enabled()) {
                return Mono.error(new FeatureDisabledException("iceberg"));
            }
            if (!java.util.Objects.equals(engine.namespace(), tech.namespace(tenant))
                    || !java.util.Objects.equals(engine.catalog(), tech.engineCatalog())) {
                // une référence hors du namespace du locataire, ou d'un autre catalogue que celui de la plateforme,
                // ne se lit jamais (défense en profondeur ; le catalogue vérifié depuis le 2026-10-20)
                return Mono.error(StandardErrorCodes.TABLE_WITHOUT_ENGINE.wrapAsException(table.getTechnicalName()));
            }
            return Mono.just(engine);
        }));
    }

    private static NothingWrittenException gone(Table table) {
        return new NothingWrittenException(StandardErrorCodes.TABLE_NOT_FOUND.getError(table.getTechnicalName()));
    }

    @Override
    public Flux<TableSnapshot> snapshots(Tenant tenant, Layer layer, Database database, Table table, int limit) {
        int bounded = Math.min(Math.max(limit, 1), MAX_SNAPSHOTS);
        return engine(tenant, layer, table).flatMapMany(engine -> technical().loadTable(tenant, engine.namespace(), engine.name())
                .switchIfEmpty(Mono.error(() -> gone(table)))
                .thenMany(technical().snapshots(tenant, engine.namespace(), engine.name(), bounded)));
    }

    @Override
    public Mono<TableStatistics> statistics(Tenant tenant, Layer layer, Database database, Table table) {
        return engine(tenant, layer, table).flatMap(engine -> technical().statistics(tenant, engine.namespace(), engine.name())
                .switchIfEmpty(Mono.error(() -> gone(table)))
                .flatMap(stats -> boundsAllowed(tenant).map(allowed -> allowed ? stats : stats.withoutBounds())));
    }

    /**
     * Le droit de voir les bornes min/max = celui de l'aperçu, sous l'identité de l'appelant. Fermé par
     * défaut : pas d'adaptateur d'aperçu, pas d'entrepôt trino, ou une erreur en le vérifiant → pas de bornes.
     */
    private Mono<Boolean> boundsAllowed(Tenant tenant) {
        TablePreviewAdapter adapter = this.previews.getIfAvailable();
        if (adapter == null) {
            return Mono.just(false);
        }
        return Mono.defer(() -> adapter.allowsPreview(tenant))
                .defaultIfEmpty(false)
                .onErrorResume(e -> Mono.just(false));
    }

    @Override
    public Mono<TablePreview> preview(Tenant tenant, Layer layer, Database database, Table table, int limit) {
        int bounded = Math.min(Math.max(limit, 1), MAX_PREVIEW);
        return engine(tenant, layer, table).flatMap(engine -> {
            TablePreviewAdapter adapter = this.previews.getIfAvailable();
            if (adapter == null) {
                return Mono.error(new FeatureDisabledException("catalog.preview"));
            }
            return adapter.preview(tenant, engine, bounded);
        });
    }

    @Override
    public Mono<Map<String, Object>> usage(Tenant tenant, Layer layer, Database database, Table table) {
        return this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, layer.getId(), CommonActions.CATALOG_READ,
                Mono.error(new FeatureDisabledException("catalog.usage")));
    }
}
