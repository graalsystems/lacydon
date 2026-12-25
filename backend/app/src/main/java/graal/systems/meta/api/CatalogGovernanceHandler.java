package graal.systems.meta.api;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Database;
import graal.systems.core.Layer;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableMaintenance;
import graal.systems.meta.GlossaryTerm;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.TableSearchQuery;
import graal.systems.meta.port.CatalogSyncInputPort;
import graal.systems.meta.port.GlossaryManagerInputPort;
import graal.systems.meta.port.MetaManagerInputPort;
import graal.systems.meta.port.TableInsightsInputPort;
import graal.systems.meta.port.TableMaintenanceAccessInputPort;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The routes of the governance layer (2026-10-19): synchronization of a layer, sub-resources
 * of a table (snapshots, statistics, preview, usages), search facets, glossary.
 *
 * <p>A table is resolved as in {@link MetaHandler} — layer, database, table, each under the layer's
 * read permission — and a missing link returns the explicit 404.</p>
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class CatalogGovernanceHandler {

    static final MediaType SYNC = MediaType.parseMediaType("application/vnd.graal.systems.v1.catalogsync+json;charset=UTF-8");
    static final MediaType SNAPSHOT = MediaType.parseMediaType("application/vnd.graal.systems.v1.tablesnapshot+json;charset=UTF-8");
    static final MediaType STATISTICS = MediaType.parseMediaType("application/vnd.graal.systems.v1.tablestatistics+json;charset=UTF-8");
    static final MediaType PREVIEW = MediaType.parseMediaType("application/vnd.graal.systems.v1.tablepreview+json;charset=UTF-8");
    static final MediaType MAINTENANCE = MediaType.parseMediaType("application/vnd.graal.systems.v1.tablemaintenance+json;charset=UTF-8");
    static final MediaType USAGE = MediaType.parseMediaType("application/vnd.graal.systems.v1.tableusage+json;charset=UTF-8");
    static final MediaType FACETS = MediaType.parseMediaType("application/vnd.graal.systems.v1.tablefacets+json;charset=UTF-8");
    static final MediaType TERM = MediaType.parseMediaType("application/vnd.graal.systems.v1.glossaryterm+json;charset=UTF-8");

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final MetaManagerInputPort meta;
    private final CatalogSyncInputPort sync;
    private final TableInsightsInputPort insights;
    private final GlossaryManagerInputPort glossary;
    private final TableMaintenanceAccessInputPort maintenance;
    private final ObjectMapper objectMapper;

    record Located(Tenant tenant, Layer layer, Database database, Table table) {
    }

    private static NothingWrittenException notFound(StandardErrorCodes code, String id) {
        return new NothingWrittenException(code.getError(id));
    }

    Mono<Located> locate(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");
        String tableId = request.pathVariable("table_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.meta.findLayerByIdOrName(tenant, layerId)
                        .switchIfEmpty(Mono.error(() -> notFound(StandardErrorCodes.LAYER_NOT_FOUND, layerId)))
                        .flatMap(layer -> this.meta.findDatabaseByIdOrName(tenant, layer, databaseId)
                                .switchIfEmpty(Mono.error(() -> notFound(StandardErrorCodes.DATABASE_NOT_FOUND, databaseId)))
                                .flatMap(database -> this.meta.findTableByIdOrName(tenant, layer, database, tableId)
                                        .switchIfEmpty(Mono.error(() -> notFound(StandardErrorCodes.TABLE_NOT_FOUND, tableId)))
                                        .map(table -> new Located(tenant, layer, database, table)))));
    }

    /** A bounded request integer; absent: {@code fallback}; not an integer: explicit 400. */
    static int intParam(ServerRequest request, String name, int fallback) {
        String raw = request.queryParam(name).orElse("").strip();
        if (raw.isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(name, "integer", raw);
        }
    }

    /** The filters of {@code GET /tables} and {@code /tables/facets}. */
    static TableSearchQuery query(ServerRequest request) {
        return new TableSearchQuery(request.queryParam("search").orElse(""), request.queryParam("layer").orElse(null),
                request.queryParam("format").orElse(null), request.queryParam("tag").orElse(null), request.queryParam("owner").orElse(null),
                request.queryParam("certification").orElse(null), request.queryParam("quality").orElse(null),
                request.queryParam("classification").orElse(null), request.queryParam("column").orElse(null),
                "true".equalsIgnoreCase(request.queryParam("include_dropped").orElse("false").strip()), graal.systems.security.rbac.GrantedResources.NONE);
    }

    // --- synchronisation ------------------------------------------------------------------------------

    public Mono<ServerResponse> synchronize(ServerRequest request) {
        String layer = request.pathVariable("layer_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.sync.synchronize(tenant, layer))
                .flatMap(report -> ServerResponse.ok().contentType(SYNC).bodyValue(report));
    }

    public Mono<ServerResponse> findSynchronization(ServerRequest request) {
        String layer = request.pathVariable("layer_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.sync.lastSynchronization(tenant, layer))
                .flatMap(report -> ServerResponse.ok().contentType(SYNC).bodyValue(report));
    }

    // --- sub-resources of a table ------------------------------------------------------------------

    public Mono<ServerResponse> snapshots(ServerRequest request) {
        return Mono.fromCallable(() -> intParam(request, "limit", 50))
                .flatMap(limit -> locate(request)
                        .flatMap(l -> this.insights.snapshots(l.tenant(), l.layer(), l.database(), l.table(), limit).collectList()))
                .flatMap(list -> ServerResponse.ok().contentType(SNAPSHOT).bodyValue(list));
    }

    public Mono<ServerResponse> statistics(ServerRequest request) {
        return locate(request)
                .flatMap(l -> this.insights.statistics(l.tenant(), l.layer(), l.database(), l.table()))
                .flatMap(stats -> ServerResponse.ok().contentType(STATISTICS).bodyValue(stats));
    }

    public Mono<ServerResponse> preview(ServerRequest request) {
        return Mono.fromCallable(() -> intParam(request, "limit", 20))
                .flatMap(limit -> {
                    if (limit < 1) {
                        return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("limit", "integer from 1 to 100", String.valueOf(limit)));
                    }
                    return locate(request).flatMap(l -> this.insights.preview(l.tenant(), l.layer(), l.database(), l.table(), Math.min(limit, 100)));
                })
                .flatMap(preview -> ServerResponse.ok().contentType(PREVIEW).bodyValue(preview));
    }

    public Mono<ServerResponse> usage(ServerRequest request) {
        return locate(request)
                .flatMap(l -> this.insights.usage(l.tenant(), l.layer(), l.database(), l.table()))
                .flatMap(usage -> ServerResponse.ok().contentType(USAGE).bodyValue(usage));
    }

    // --- maintenance (ADR 0135) --------------------------------------------------------------------

    public Mono<ServerResponse> findMaintenances(ServerRequest request) {
        return Mono.fromCallable(() -> intParam(request, "limit", 10))
                .flatMap(limit -> locate(request)
                        .flatMap(l -> this.maintenance.latest(l.tenant(), l.layer(), l.database(), l.table(), limit).collectList()))
                .flatMap(list -> ServerResponse.ok().contentType(MAINTENANCE).bodyValue(list));
    }

    public Mono<ServerResponse> requestMaintenance(ServerRequest request) {
        return locate(request)
                // the body is read leniently: the permission is checked before anything in it is refused
                .flatMap(l -> request.bodyToMono(String.class).defaultIfEmpty("")
                        .flatMap(body -> this.maintenance.request(l.tenant(), l.layer(), l.database(), l.table(), maintenanceRequest(body))))
                .flatMap(created -> ServerResponse.accepted().contentType(MAINTENANCE).bodyValue(created));
    }

    public Mono<ServerResponse> cancelMaintenance(ServerRequest request) {
        String id = request.pathVariable("maintenance_id");
        return locate(request)
                .flatMap(l -> this.maintenance.cancel(l.tenant(), l.layer(), l.database(), l.table(), id))
                .flatMap(cancelled -> ServerResponse.ok().contentType(MAINTENANCE).bodyValue(cancelled));
    }

    /** What cannot be read is left empty or out of range: the port refuses it, with the field's name. */
    TableMaintenance.Request maintenanceRequest(String body) {
        JsonNode json;
        try {
            json = this.objectMapper.readTree(body);
        } catch (JacksonException e) {
            json = null;
        }
        if (json == null || !json.isObject()) {
            return new TableMaintenance.Request(List.of(), null, null);
        }
        List<String> operations = new ArrayList<>();
        json.path("operations").forEach(o -> operations.add(o.asString("")));
        return new TableMaintenance.Request(operations, integer(json.get("retention_days")), integer(json.get("merge_below_mb")));
    }

    private static Integer integer(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        return value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : -1;
    }

    // --- search --------------------------------------------------------------------------------------

    public Mono<ServerResponse> facets(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.meta.findTableFacets(tenant, query(request)))
                .flatMap(facets -> ServerResponse.ok().contentType(FACETS).bodyValue(facets));
    }

    // --- glossary --------------------------------------------------------------------------------------

    private static Mono<ServerResponse> conflict(graal.systems.meta.GlossaryTermConflictException e) {
        return ServerResponse.status(HttpStatus.CONFLICT).contentType(Constants.DATA_ERROR).bodyValue(e.getError());
    }

    public Mono<ServerResponse> findTerms(ServerRequest request) {
        return Mono.fromCallable(() -> intParam(request, "limit", 100))
                .flatMap(limit -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant -> this.glossary.findTerms(tenant, request.queryParam("search").orElse(null), limit).collectList()))
                .flatMap(list -> ServerResponse.ok().contentType(TERM).bodyValue(list));
    }

    public Mono<ServerResponse> createTerm(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> request.bodyToMono(GlossaryTerm.class)
                        .switchIfEmpty(Mono.error(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                        .flatMap(term -> this.glossary.createTerm(tenant, term)))
                .flatMap(term -> ServerResponse.created(request.uriBuilder().pathSegment(term.getId()).build())
                        .contentType(TERM).bodyValue(term))
                .onErrorResume(graal.systems.meta.GlossaryTermConflictException.class, CatalogGovernanceHandler::conflict);
    }

    private Mono<GlossaryTerm> term(Tenant tenant, String id) {
        return this.glossary.findTermById(tenant, id)
                .switchIfEmpty(Mono.error(() -> new NothingWrittenException(StandardErrorCodes.GLOSSARY_TERM_NOT_FOUND.getError())));
    }

    static final MediaType ATLAS_IMPORT = MediaType.parseMediaType("application/vnd.graal.systems.v1.atlasimport+json;charset=UTF-8");

    /** {@code POST /imports/atlas} (ADR 0105, lot H9): 201 if at least one term is created, 200 otherwise (dry run included). */
    public Mono<ServerResponse> importAtlas(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.glossary.importAtlas(tenant, request.bodyToMono(JsonNode.class)))
                .flatMap(report -> {
                    boolean created = report.get("terms") instanceof java.util.List<?> terms && terms.stream()
                            .anyMatch(t -> t instanceof java.util.Map<?, ?> m && "created".equals(m.get("action")));
                    return (created ? ServerResponse.status(HttpStatus.CREATED) : ServerResponse.ok())
                            .contentType(ATLAS_IMPORT).bodyValue(report);
                });
    }

    public Mono<ServerResponse> findTerm(ServerRequest request) {
        String id = request.pathVariable("term_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> term(tenant, id))
                .flatMap(term -> ServerResponse.ok().contentType(TERM).bodyValue(term));
    }

    public Mono<ServerResponse> updateTerm(ServerRequest request) {
        String id = request.pathVariable("term_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> term(tenant, id)
                        .flatMap(old -> request.bodyToMono(JsonNode.class)
                                .map(JsonUtils::toJsonPatch)
                                .flatMap(patch -> this.glossary.updateTerm(tenant, old,
                                        JsonUtils.applyPatch(this.objectMapper, patch, old, GlossaryTerm.class)))))
                .flatMap(term -> ServerResponse.ok().contentType(TERM).bodyValue(term))
                .onErrorResume(graal.systems.meta.GlossaryTermConflictException.class, CatalogGovernanceHandler::conflict);
    }

    public Mono<ServerResponse> deleteTerm(ServerRequest request) {
        String id = request.pathVariable("term_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.glossary.deleteTerm(tenant, id))
                .flatMap(term -> ServerResponse.accepted().build())
                .switchIfEmpty(Mono.error(() -> new NothingWrittenException(StandardErrorCodes.GLOSSARY_TERM_NOT_FOUND.getError())));
    }

    public Mono<ServerResponse> findTermAssets(ServerRequest request) {
        String id = request.pathVariable("term_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.glossary.findAssets(tenant, id).collectList())
                .flatMap(list -> ServerResponse.ok().contentType(TERM).bodyValue(list));
    }
}
