package graal.systems.system.storage.job.jdbc;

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

import graal.systems.core.NothingWrittenException;
import graal.systems.system.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;

import org.springframework.r2dbc.core.Parameter;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcWorkspaceRepositoryAdapterImpl implements WorkspaceRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    public BiFunction<Row, RowMetadata, Workspace> workspaceMapper = (row, meta) -> {
        Workspace workspace = new Workspace();
        workspace.setId(row.get("id", String.class));
        workspace.setUpdated(row.get("updated", Instant.class));
        workspace.setCreated(row.get("created", Instant.class));
        workspace.setName(row.get("name", String.class));
        workspace.setDescription(row.get("description", String.class));
        workspace.setInfrastructureId(row.get("infrastructure_id", String.class));
        workspace.setInstanceType(row.get("instance_type", String.class));
        workspace.setProjectId(row.get("project_id", String.class));
        workspace.setOwner(row.get("owner", String.class));

        workspace.setVersion(row.get("version", String.class));
        workspace.setType(row.get("type", String.class));
        workspace.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        Map<String, String> labels = JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        });
        workspace.setLabels(labels == null ? new HashMap<>() : labels);
        return workspace;
    };

    /** Étiquettes en JSON ; aucune → NULL (jamais `{}` écrit pour un champ absent). */
    private Parameter labelsOf(Workspace workspace) {
        Map<String, String> labels = workspace.getLabels();
        return fromOrEmpty(labels == null || labels.isEmpty() ? null
                : JsonUtils.toJson(this.objectMapper, labels, new TypeReference<>() {
                }), String.class);
    }

    public BiFunction<Row, RowMetadata, Long> totalMapper = (row, meta) -> {
        return row.get("total", Long.class);
    };

    @Override
    public Mono<Workspace> updateWorkspace(Tenant tenant, Workspace workspace) {
        return this.databaseClient
                .sql("""
                        update s_system.workspace set 
                        name = :name,
                        description = :description, 
                        metadata = :metadata,
                        project_id = :project_id,
                        labels = :labels,
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("name", fromOrEmpty(workspace.getName(), String.class))
                .bind("description", fromOrEmpty(workspace.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workspace.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("project_id", fromOrEmpty(workspace.getProjectId(), String.class))
                .bind("labels", labelsOf(workspace))
                .bind("updated", workspace.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("id", workspace.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(workspace, () -> StandardErrorCodes.WORKSPACE_NOT_FOUND.getError(workspace.getId())))
                ;
    }

    @Override
    public Mono<Workspace> createWorkspace(Tenant tenant, Workspace workspace) {
        return this.databaseClient
                .sql("""
                        insert into s_system.workspace (
                            id, 
                            tenant_id, 
                            created, 
                            name, 
                            description, 
                            owner, 
                            type, 
                            version, 
                            updated,
                            infrastructure_id,
                            instance_type,
                            project_id,
                            labels,
                            metadata
                        ) values (
                            :id, 
                            :tenant_id, 
                            :created, 
                            :name, 
                            :description, 
                            :owner, 
                            :type, 
                            :version, 
                            :updated,
                            :infrastructure_id,
                            :instance_type,
                            :project_id,
                            :labels,
                            :metadata
                        )
                        """)
                .bind("id", workspace.getId())
                .bind("tenant_id", tenant.getId())
                .bind("created", workspace.getCreated())
                .bind("name", workspace.getName())
                .bind("description", fromOrEmpty(workspace.getDescription(), String.class))
                .bind("owner", workspace.getOwner())
                .bind("version", workspace.getVersion())
                .bind("type", workspace.getType())
                .bind("infrastructure_id", workspace.getInfrastructureId())
                .bind("instance_type", workspace.getInstanceType())
                .bind("project_id", fromOrEmpty(workspace.getProjectId(), String.class))
                .bind("labels", labelsOf(workspace))
                .bind("updated", workspace.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workspace.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(workspace);
    }

    @Override
    public Mono<Void> deleteWorkspace(Tenant tenant, Workspace workspace) {
        return this.databaseClient
                .sql("delete from s_system.workspace where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", workspace.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.WORKSPACE_NOT_FOUND.getError(workspace.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Workspace>> findWorkspaces(Tenant tenant, Pageable pageable) {
        String resultsSql = "select * from s_system.workspace where tenant_id = :tenant_id limit :limit offset :offset";
        String countSql = "select count(*) as total from s_system.workspace where tenant_id = :tenant_id";
        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bind("tenant_id", tenant.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.workspaceMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bind("tenant_id", tenant.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2())); // TODO
    }

    @Override
    public Mono<Void> markWorkspaceStopped(Tenant tenant, String workspaceId, boolean stopped) {
        return this.databaseClient
                .sql("update s_system.workspace set stopped = :stopped where tenant_id = :tenant_id and id = :id")
                .bind("stopped", stopped)
                .bind("tenant_id", tenant.getId())
                .bind("id", workspaceId)
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.WORKSPACE_NOT_FOUND.getError(workspaceId)));
    }

    @Override
    public Mono<Void> markWorkspaceStarted(Tenant tenant, String workspaceId, Instant at) {
        return this.databaseClient
                .sql("update s_system.workspace set stopped = false, started = :at where tenant_id = :tenant_id and id = :id")
                .bind("at", at)
                .bind("tenant_id", tenant.getId())
                .bind("id", workspaceId)
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.WORKSPACE_NOT_FOUND.getError(workspaceId)));
    }

    @Override
    public Mono<Instant> findRunningSince(Tenant tenant, String workspaceId) {
        return this.databaseClient
                .sql("select cast(coalesce(started, cast(created as timestamptz)) as timestamptz) as since from s_system.workspace"
                        + " where tenant_id = :tenant_id and id = :id and stopped = false")
                .bind("tenant_id", tenant.getId())
                .bind("id", workspaceId)
                .map((row, meta) -> java.util.Optional.ofNullable(row.get("since", java.time.OffsetDateTime.class)))
                .one()
                .flatMap(since -> Mono.justOrEmpty(since.map(java.time.OffsetDateTime::toInstant)));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Workspace> findRunningWorkspacesOnInfrastructures(Tenant tenant) {
        return this.databaseClient
                .sql("select * from s_system.workspace where tenant_id = :tenant_id and infrastructure_id is not null and stopped = false")
                .bind("tenant_id", tenant.getId())
                .map(this.workspaceMapper)
                .all();
    }

    @Override
    public Flux<Workspace> findAllWorkspaces(Tenant tenant) {
        String resultsSql = "select * from s_system.workspace where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(resultsSql)
                .bind("tenant_id", tenant.getId())
                .map(this.workspaceMapper)
                .all();
    }


    @Transactional(readOnly = true)
    public Mono<Workspace> findWorkspaceById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.workspace where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.workspaceMapper)
                .one();
    }


    @Override
    public Mono<Void> touchWorkspace(String tenantId, String workspaceId, Instant at) {
        return this.databaseClient
                .sql("update s_system.workspace set last_activity = :at where tenant_id = :tenant_id and id = :id "
                        + "and (last_activity is null or last_activity < :at)")
                .bind("at", at)
                .bind("tenant_id", tenantId)
                .bind("id", workspaceId)
                .then();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<IdleWorkspace> findIdleWorkspaces(Instant before) {
        return this.databaseClient
                .sql("select * from s_system.workspace where coalesce(last_activity, created) < :before order by coalesce(last_activity, created)")
                .bind("before", before)
                .map((row, meta) -> new IdleWorkspace(row.get("tenant_id", String.class), this.workspaceMapper.apply(row, meta)))
                .all();
    }

}
