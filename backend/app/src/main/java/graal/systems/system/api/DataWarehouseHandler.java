package graal.systems.system.api;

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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseQuery;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.LoggingManagerInputPort;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.rest.JsonUtils;
import graal.systems.rest.PageUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.system.api.Constants.DATA_DATAWAREHOUSE;
import static graal.systems.system.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DataWarehouseHandler {
    private final DataWarehouseManagerInputPort dataWarehouseManagerInputPort;
    private final LoggingManagerInputPort loggingManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;
    private final ManagedConnectionLinks managedConnections;

    public Mono<ServerResponse> findDataWarehouses(ServerRequest request) {
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.dataWarehouseManagerInputPort.findDataWarehousesWithStatus(tenant, pageRequest)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_DATAWAREHOUSE)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> findDataWarehouseById(ServerRequest request) {
        String dataWarehouseId = request.pathVariable("datawarehouse_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.dataWarehouseManagerInputPort.findDataWarehouseById(tenant, dataWarehouseId)
                                .flatMap(m -> this.managedConnections.named(tenant, m))
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_DATAWAREHOUSE)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.getError(dataWarehouseId))
                                ));
    }

    public Mono<ServerResponse> createDataWarehouse(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(DataWarehouse.class)
                                .flatMap(dataWarehouse -> this.dataWarehouseManagerInputPort.createDataWarehouse(tenant, dataWarehouse))
                                // ADR 0108 : après le commit de l'entrepôt, sa connexion dans son projet.
                                .flatMap(m -> this.managedConnections.ensure(tenant, m))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_DATAWAREHOUSE)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> findChanges(ServerRequest request) {
        String dataWarehouseId = request.pathVariable("datawarehouse_id");
        Pageable pageRequest = PageUtils.getPageable(request);

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.dataWarehouseManagerInputPort.findDataWarehouseById(tenant, dataWarehouseId)
                                .flatMap(dataWarehouse ->
                                        this.dataWarehouseManagerInputPort.findChangesForDataWarehouse(tenant, dataWarehouse, pageRequest)
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_DATAWAREHOUSE)
                                                        .bodyValue(m))
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.getError(dataWarehouseId))
                                )
                );
    }

    public Mono<ServerResponse> addChanges(ServerRequest request) {
        String dataWarehouseId = request.pathVariable("datawarehouse_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.dataWarehouseManagerInputPort.findDataWarehouseById(tenant, dataWarehouseId)
                                .flatMap(dataWarehouse ->
                                        this.dataWarehouseManagerInputPort.createChangesForDataWarehouse(
                                                        tenant,
                                                        dataWarehouse,
                                                        request.body(BodyExtractors.toParts())
                                                                .ofType(FilePart.class)
                                                                .map(part -> {
                                                                    ByteBufferBlob blob = new ByteBufferBlob();
                                                                    blob.setData(part.content());
                                                                    BlobMetadata metadata = new BlobMetadata();
                                                                    metadata.setFilename(part.headers().getContentDisposition().getFilename());
                                                                    metadata.setSize(part.headers().getContentLength());
                                                                    metadata.setContentType(part.headers().getContentType());
                                                                    blob.setMetadata(metadata);
                                                                    return blob;
                                                                }))
                                                .flatMap(m -> ServerResponse.status(HttpStatus.CREATED).build())
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.getError(dataWarehouseId))
                                ));
    }

    public Mono<ServerResponse> deleteDataWarehouseById(ServerRequest request) {
        String dataWarehouseId = request.pathVariable("datawarehouse_id");
        // `purge` (ADR 0100, additif) : retire aussi les volumes d'une base gérée ; absent ou false, ils sont gardés.
        String purgeParameter = request.queryParam("purge").orElse("false");
        if (!"true".equals(purgeParameter) && !"false".equals(purgeParameter)) {
            return Mono.error(graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("purge", "a boolean", purgeParameter));
        }
        boolean purge = "true".equals(purgeParameter);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.dataWarehouseManagerInputPort.deleteDataWarehouseById(tenant, dataWarehouseId, purge)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.getError(dataWarehouseId))
                                ));
    }

    /** {@code POST /datawarehouses/{id}/start} (ADR 0100) : 202 ; 404 si l'entrepôt n'existe pas. */
    public Mono<ServerResponse> startDataWarehouse(ServerRequest request) {
        String dataWarehouseId = request.pathVariable("datawarehouse_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> accepted(this.dataWarehouseManagerInputPort.startDataWarehouse(tenant, dataWarehouseId), dataWarehouseId));
    }

    /** {@code POST /datawarehouses/{id}/stop} (ADR 0100) : 202 ; le volume reste. */
    public Mono<ServerResponse> stopDataWarehouse(ServerRequest request) {
        String dataWarehouseId = request.pathVariable("datawarehouse_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> accepted(this.dataWarehouseManagerInputPort.stopDataWarehouse(tenant, dataWarehouseId), dataWarehouseId));
    }

    /**
     * {@code POST /datawarehouses/{id}/rotate} (ADR 0113, suite 3) : 202, les secrets d'un Trino dédié en marche tournent ;
     * 400 s'il n'est pas dédié ou pas {@code running}, 403 sans {@code /datawarehouse/edit}, 404, 501 coupée. Sans corps.
     */
    public Mono<ServerResponse> rotateDataWarehouse(ServerRequest request) {
        String dataWarehouseId = request.pathVariable("datawarehouse_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> accepted(this.dataWarehouseManagerInputPort.rotateDataWarehouse(tenant, dataWarehouseId), dataWarehouseId));
    }

    /**
     * {@code POST /datawarehouses/{id}/promote} (ADR 0119) : 202, le cluster adopté (standby) devient inscriptible ; 400 s'il
     * n'est pas un cluster adopté, 403 sans {@code /datawarehouse/edit}, 404, 409 s'il n'est plus standby, 501 coupée. Sans corps.
     */
    public Mono<ServerResponse> promoteDataWarehouse(ServerRequest request) {
        String dataWarehouseId = request.pathVariable("datawarehouse_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> accepted(this.dataWarehouseManagerInputPort.promoteDataWarehouse(tenant, dataWarehouseId), dataWarehouseId));
    }

    /**
     * {@code POST /datawarehouses/{id}/upgrade} (ADR 0100, addendum) : 202, la montée de majeure PostgreSQL est lancée ; 400 si ce
     * n'est pas une PostgreSQL gérée, 403 sans {@code /datawarehouse/edit}, 404, 409 {@code DATAWAREHOUSE_UPGRADE_REFUSED}, 501
     * coupée. Sans corps ; la cible est celle que la plateforme déploie.
     */
    public Mono<ServerResponse> upgradeDataWarehouse(ServerRequest request) {
        String dataWarehouseId = request.pathVariable("datawarehouse_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> accepted(this.dataWarehouseManagerInputPort.upgradeDataWarehouse(tenant, dataWarehouseId), dataWarehouseId));
    }

    private Mono<ServerResponse> accepted(Mono<DataWarehouse> done, String dataWarehouseId) {
        return done.flatMap(d -> ServerResponse.accepted().build())
                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                        .contentType(Constants.DATA_ERROR)
                        .bodyValue(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.getError(dataWarehouseId)));
    }

    private DataWarehouse applyPatchToDataWarehouse(JsonPatch patch, DataWarehouse targetDataWarehouse) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetDataWarehouse, DataWarehouse.class);
    }

    public Mono<ServerResponse> updateDataWarehouse(ServerRequest request) {
        String dataWarehouseId = request.pathVariable("datawarehouse_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.dataWarehouseManagerInputPort.findDataWarehouseById(tenant, dataWarehouseId)
                                .flatMap(dataWarehouse ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.dataWarehouseManagerInputPort.updateDataWarehouse(tenant, dataWarehouse, applyPatchToDataWarehouse(p, dataWarehouse))
                                                                // Rattaché, détaché, changé de projet : la connexion suit.
                                                                .flatMap(e -> this.managedConnections.ensure(tenant, e))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(DATA_DATAWAREHOUSE)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.getError(dataWarehouseId))
                                ));
    }

    public Mono<ServerResponse> getLogs(ServerRequest request) {
        String workspaceId = request.pathVariable("datawarehouse_id");
        String cursor = request.queryParam("cursor").orElse(null);

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.dataWarehouseManagerInputPort.findDataWarehouseById(tenant, workspaceId)
                                .flatMap(w -> this.loggingManagerInputPort.getLogs(tenant, w, cursor)
                                        .flatMap(e -> ServerResponse.ok()
                                                .header("X-Cursor", e.getCursor())
                                                .contentType(Constants.DATA_LOG)
                                                .bodyValue(e.getLogs()))

                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKSPACE_NOT_FOUND.getError(workspaceId))
                                )
                );
    }

    /**
     * {@code POST /datawarehouses/{datawarehouseId}/queries} (ADR 0020 §5) : une instruction de
     * LECTURE, une page de résultat. L'entrepôt est d'abord relu sous {@code /datawarehouse/read}
     * (404 s'il n'existe pas) ; un corps sans {@code sql} rend 400 {@code MISSING_PARAMETER}.
     */
    public Mono<ServerResponse> queryDataWarehouse(ServerRequest request) {
        String dataWarehouseId = request.pathVariable("datawarehouse_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> request.bodyToMono(DataWarehouseQuery.class)
                        .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("sql")))
                        .flatMap(query -> {
                            if (query.getSql() == null || query.getSql().isBlank()) {
                                return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("sql"));
                            }
                            return this.dataWarehouseManagerInputPort.findDataWarehouseById(tenant, dataWarehouseId)
                                    .flatMap(dataWarehouse -> this.dataWarehouseManagerInputPort.queryDataWarehouse(tenant, dataWarehouse, query)
                                            .flatMap(result -> ServerResponse.ok()
                                                    .contentType(Constants.DATA_QUERY)
                                                    .bodyValue(result)))
                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                            .contentType(DATA_ERROR)
                                            .bodyValue(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.getError(dataWarehouseId)));
                        }));
    }

    public Mono<ServerResponse> findTables(ServerRequest request) {
        String dataWarehouseId = request.pathVariable("datawarehouse_id");
//        Pageable pageRequest = PageUtils.getPageable(request);

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.dataWarehouseManagerInputPort.findDataWarehouseById(tenant, dataWarehouseId)
                                .flatMap(dataWarehouse ->
                                        this.dataWarehouseManagerInputPort.findTablesForDataWarehouse(tenant, dataWarehouse)
                                                .collectList()
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_TABLE)
                                                        .bodyValue(m))
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.getError(dataWarehouseId))
                                )
                );
    }
}
