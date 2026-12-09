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
import graal.systems.system.Project;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcProjectRepositoryAdapterImpl implements ProjectRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Project> projectMapper = (row, meta) -> {
        Project project = new Project();
        project.setId(row.get("id", String.class));
        project.setName(row.get("name", String.class));
        project.setScope(row.get("scope", String.class));
        project.setBanner(row.get("banner", String.class));
        project.setDescription(row.get("description", String.class));
        project.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));
        project.setUpdated(row.get("updated", Instant.class));
        project.setCreated(row.get("created", Instant.class));
        project.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        project.setLocked(row.get("locked", Boolean.class));

        project.setFavorite(row.get("favorite", Boolean.class));
        project.setBadge(row.get("badge", String.class));
        project.setOwner(row.get("owner", String.class));
        return project;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Project> updateProject(Tenant tenant, Project project) {
        return this.databaseClient
                .sql("""
                        update s_system.project set 
                        name = :name,
                        description = :description, 
                        metadata = :metadata,
                        labels = :labels,
                        updated = :updated,
                        locked = :locked,
                        favorite = :favorite,
                        badge = :badge
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("name", project.getName())
                .bind("description", fromOrEmpty(project.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, project.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, project.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("updated", project.getUpdated())
                .bind("locked", project.isLocked())
                .bind("badge", project.getBadge())
                .bind("favorite", project.isFavorite())
                .bind("tenant_id", tenant.getId())
                .bind("id", project.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(project, () -> StandardErrorCodes.PROJECT_NOT_FOUND.getError(project.getId())))
                ;
    }

    @Override
    public Mono<Project> createProject(Tenant tenant, Project project) {
        return this.databaseClient
                .sql("""
                        insert into s_system.project(
                            id, 
                            tenant_id, 
                            name, 
                            description,
                            scope,
                            banner,
                            labels,
                            created, 
                            updated,
                            metadata,
                            locked,
                            favorite,
                            owner,
                            badge
                        ) values (
                            :id, 
                            :tenant_id, 
                            :name,
                            :description,
                            :scope,
                            :banner,
                            :labels,
                            :created, 
                            :updated,
                            :metadata,
                            :locked,
                            :favorite,
                            :owner,
                            :badge
                        )
                        """)
                .bind("id", project.getId())
                .bind("tenant_id", tenant.getId())
                .bind("name", project.getName())
                .bind("description", fromOrEmpty(project.getDescription(), String.class))
                .bind("scope", project.getScope())
                .bind("banner", fromOrEmpty(project.getBanner(), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, project.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("created", project.getCreated())
                .bind("updated", project.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, project.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("locked", project.isLocked())
                .bind("favorite", project.isFavorite())
                .bind("owner", fromOrEmpty(project.getOwner(), String.class))
                .bind("badge", project.getBadge())
                .then()
                .thenReturn(project);
    }

    @Override
    public Mono<Void> deleteProject(Tenant tenant, Project project) {
        return this.databaseClient
                .sql("delete from s_system.project where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", project.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.PROJECT_NOT_FOUND.getError(project.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Project> findProjectsWithUserScope(Tenant tenant) {
        String sql = "select * from s_system.project where tenant_id = :tenant_id and scope = 'user'";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.projectMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Project> findProjectById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.project where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.projectMapper)
                .one();
    }

    @Transactional(readOnly = true)
    public Mono<Project> findProjectWithSystemScope(Tenant tenant) {
        return this.databaseClient
                .sql("select * from s_system.project where tenant_id = :tenant_id and scope = 'system'")
                .bind("tenant_id", tenant.getId())
                .map(this.projectMapper)
                .one();
    }
}
