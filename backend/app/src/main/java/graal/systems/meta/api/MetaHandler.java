package graal.systems.meta.api;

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
import graal.systems.core.Database;
import graal.systems.core.Field;
import graal.systems.core.Layer;
import graal.systems.core.Table;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.port.MetaManagerInputPort;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class MetaHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final MetaManagerInputPort metaManagerInputPort;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findLayers(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayers(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_LAYER)
                                        .bodyValue(m))
                );
    }

    public Mono<ServerResponse> findLayerByLayerId(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_LAYER)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                ));
    }

    public Mono<ServerResponse> createLayer(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Layer.class)
                                .flatMap(layer -> this.metaManagerInputPort.createLayer(tenant, layer))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_LAYER)
                                        .bodyValue(m))
                );
    }

    public Mono<ServerResponse> deleteLayerByLayerId(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.deleteLayerByIdOrName(tenant, layerId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> updateLayer(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.metaManagerInputPort.updateLayer(tenant, layer, applyPatchToLayer(p, layer))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_LAYER)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    private Layer applyPatchToLayer(JsonPatch patch, Layer targetLayer) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetLayer, Layer.class);
    }

    private Database applyPatchToDatabase(JsonPatch patch, Database targetDatabase) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetDatabase, Database.class);
    }

    private Table applyPatchToTable(JsonPatch patch, Table targetTable) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetTable, Table.class);
    }

    private Field applyPatchToField(JsonPatch patch, Field targetField) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetField, Field.class);
    }

    public Mono<ServerResponse> findDatabasesByLayerId(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabases(tenant, layer)
                                                .collectList()
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_DATABASE)
                                                        .bodyValue(m))
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> createDatabase(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        request.bodyToMono(Database.class)
                                                .flatMap(database -> this.metaManagerInputPort.createDatabase(tenant, layer, database))
                                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                                        .contentType(Constants.DATA_DATABASE)
                                                        .bodyValue(m))
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> findDatabaseByLayerIdAndDatabaseId(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_DATABASE)
                                                        .bodyValue(m))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(databaseId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> deleteDatabaseByDatabaseId(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.deleteDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(m -> ServerResponse.accepted().build())
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(databaseId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> updateDatabase(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(database ->
                                                        request.bodyToMono(JsonNode.class)
                                                                .map(JsonUtils::toJsonPatch)
                                                                .flatMap(p ->
                                                                        this.metaManagerInputPort.updateDatabase(tenant, layer, database, applyPatchToDatabase(p, database))
                                                                                .flatMap(e -> ServerResponse.ok()
                                                                                        .contentType(Constants.DATA_DATABASE)
                                                                                        .bodyValue(e)))
                                                )
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(databaseId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> findTablesByLayerIdAndDatabaseId(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(database ->
                                                        this.metaManagerInputPort.findTables(tenant, layer, database)
                                                                .collectList()
                                                                .flatMap(m -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_TABLE)
                                                                        .bodyValue(m))
                                                )
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(layerId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> createTable(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(database ->
                                                        request.bodyToMono(Table.class)
                                                                .flatMap(table ->
                                                                        this.metaManagerInputPort.createTable(tenant, layer, database, table)
                                                                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                                                                        .contentType(Constants.DATA_TABLE)
                                                                                        .bodyValue(m))
                                                                )
                                                )
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(layerId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> findTableByLayerIdAndDatabaseIdAndTableId(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");
        String tableId = request.pathVariable("table_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(database ->
                                                        this.metaManagerInputPort.findTableByIdOrName(tenant, layer, database, tableId)
                                                                .flatMap(m -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_TABLE)
                                                                        .bodyValue(m))
                                                )
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(layerId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> deleteTableByTableId(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");
        String tableId = request.pathVariable("table_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(database ->
                                                        this.metaManagerInputPort.deleteTableByIdOrName(tenant, layer, database, tableId)
                                                                .flatMap(m -> ServerResponse.accepted().build())
                                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                        .contentType(Constants.DATA_ERROR)
                                                                        .bodyValue(StandardErrorCodes.TABLE_NOT_FOUND.getError(tableId))
                                                                )
                                                )
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(layerId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> updateTable(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");
        String tableId = request.pathVariable("table_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(database ->
                                                        this.metaManagerInputPort.findTableByIdOrName(tenant, layer, database, tableId)
                                                                .flatMap(table ->
                                                                        request.bodyToMono(JsonNode.class)
                                                                                .map(JsonUtils::toJsonPatch)
                                                                                .flatMap(p ->
                                                                                        this.metaManagerInputPort.updateTable(tenant, layer, database, table, applyPatchToTable(p, table))
                                                                                                .flatMap(e -> ServerResponse.ok()
                                                                                                        .contentType(Constants.DATA_TABLE)
                                                                                                        .bodyValue(e)))
                                                                )
                                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                        .contentType(Constants.DATA_ERROR)
                                                                        .bodyValue(StandardErrorCodes.TABLE_NOT_FOUND.getError(tableId))
                                                                )
                                                )
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(databaseId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> findFieldsByLayerIdAndDatabaseIdAndTableId(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");
        String tableId = request.pathVariable("table_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(database ->
                                                        this.metaManagerInputPort.findTableByIdOrName(tenant, layer, database, tableId)
                                                                .flatMap(table ->
                                                                        this.metaManagerInputPort.findFields(tenant, layer, database, table)
                                                                                .collectList()
                                                                                .flatMap(m -> ServerResponse.ok()
                                                                                        .contentType(Constants.DATA_FIELD)
                                                                                        .bodyValue(m))
                                                                )
                                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                        .contentType(Constants.DATA_ERROR)
                                                                        .bodyValue(StandardErrorCodes.TABLE_NOT_FOUND.getError(tableId))
                                                                )
                                                )
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(layerId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> createField(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");
        String tableId = request.pathVariable("table_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(database ->
                                                        this.metaManagerInputPort.findTableByIdOrName(tenant, layer, database, tableId)
                                                                .flatMap(table ->
                                                                        request.bodyToMono(Field.class)
                                                                                .flatMap(field ->
                                                                                        this.metaManagerInputPort.createField(tenant, layer, database, table, field)
                                                                                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                                                                                        .contentType(Constants.DATA_FIELD)
                                                                                                        .bodyValue(m))
                                                                                )
                                                                )
                                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                        .contentType(Constants.DATA_ERROR)
                                                                        .bodyValue(StandardErrorCodes.TABLE_NOT_FOUND.getError(tableId))
                                                                )
                                                )
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(layerId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> updateField(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");
        String tableId = request.pathVariable("table_id");
        String fieldId = request.pathVariable("field_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(database ->
                                                        this.metaManagerInputPort.findTableByIdOrName(tenant, layer, database, tableId)
                                                                .flatMap(table ->
                                                                        this.metaManagerInputPort.findFieldByIdOrName(tenant, layer, database, table, fieldId)
                                                                                .flatMap(field ->
                                                                                        request.bodyToMono(JsonNode.class)
                                                                                                .map(JsonUtils::toJsonPatch)
                                                                                                .flatMap(p ->
                                                                                                        this.metaManagerInputPort.updateField(tenant, layer, database, table, field, applyPatchToField(p, field))
                                                                                                                .flatMap(e -> ServerResponse.ok()
                                                                                                                        .contentType(Constants.DATA_FIELD)
                                                                                                                        .bodyValue(e)))
                                                                                )
                                                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                                        .contentType(Constants.DATA_ERROR)
                                                                                        .bodyValue(StandardErrorCodes.FIELD_NOT_FOUND.getError(fieldId))
                                                                                )
                                                                )
                                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                        .contentType(Constants.DATA_ERROR)
                                                                        .bodyValue(StandardErrorCodes.TABLE_NOT_FOUND.getError(tableId))
                                                                )
                                                )
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(databaseId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> deleteFieldByFieldId(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");
        String tableId = request.pathVariable("table_id");
        String fieldId = request.pathVariable("field_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(database ->
                                                        this.metaManagerInputPort.findTableByIdOrName(tenant, layer, database, tableId)
                                                                .flatMap(table ->
                                                                        this.metaManagerInputPort.deleteFieldByIdOrName(tenant, layer, database, table, fieldId)
                                                                                .flatMap(m -> ServerResponse.accepted().build())
                                                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                                        .contentType(Constants.DATA_ERROR)
                                                                                        .bodyValue(StandardErrorCodes.FIELD_NOT_FOUND.getError(fieldId))
                                                                                )
                                                                )
                                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                        .contentType(Constants.DATA_ERROR)
                                                                        .bodyValue(StandardErrorCodes.TABLE_NOT_FOUND.getError(tableId))
                                                                )
                                                )
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(layerId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    public Mono<ServerResponse> findFieldByLayerIdAndDatabaseIdAndTableIdAndFieldId(ServerRequest request) {
        String layerId = request.pathVariable("layer_id");
        String databaseId = request.pathVariable("database_id");
        String tableId = request.pathVariable("table_id");
        String fieldId = request.pathVariable("field_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.metaManagerInputPort.findLayerByIdOrName(tenant, layerId)
                                .flatMap(layer ->
                                        this.metaManagerInputPort.findDatabaseByIdOrName(tenant, layer, databaseId)
                                                .flatMap(database ->
                                                        this.metaManagerInputPort.findTableByIdOrName(tenant, layer, database, tableId)
                                                                .flatMap(table ->
                                                                        this.metaManagerInputPort.findFieldByIdOrName(tenant, layer, database, table, fieldId)
                                                                                .flatMap(m -> ServerResponse.ok()
                                                                                        .contentType(Constants.DATA_FIELD)
                                                                                        .bodyValue(m))
                                                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                                        .contentType(Constants.DATA_ERROR)
                                                                                        .bodyValue(StandardErrorCodes.FIELD_NOT_FOUND.getError(fieldId))
                                                                                )
                                                                )
                                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                        .contentType(Constants.DATA_ERROR)
                                                                        .bodyValue(StandardErrorCodes.TABLE_NOT_FOUND.getError(tableId))
                                                                )
                                                )
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.DATABASE_NOT_FOUND.getError(layerId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerId))
                                )
                );
    }

    /** {@code GET /tables?search=&limit=} (F5.3, lot L07). */
    public Mono<ServerResponse> searchTables(ServerRequest request) {
        int limit;
        try {
            limit = Integer.parseInt(request.queryParam("limit").orElse("50").strip());
        } catch (NumberFormatException e) {
            return Mono.error(graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("limit", "integer", request.queryParam("limit").orElse("")));
        }
        int bounded = limit;
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.metaManagerInputPort.searchTables(tenant, CatalogGovernanceHandler.query(request), bounded).collectList())
                .flatMap(list -> ServerResponse.ok().contentType(Constants.DATA_TABLE).bodyValue(list));
    }
}
