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
import graal.systems.system.Dependency;
import graal.systems.system.Runtime;
import graal.systems.system.RuntimeVersion;
import graal.systems.system.adapter.RuntimeMetadataRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcRuntimeMetadataRepositoryAdapterImpl implements RuntimeMetadataRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Runtime> runtimeMapper = (row, meta) -> {
        Runtime runtime = new Runtime();
        runtime.setId(row.get("id", String.class));
        runtime.setJobId(row.get("job_id", String.class));
        runtime.setName(row.get("name", String.class));
        runtime.setTechnicalName(row.get("technical_name", String.class));
        runtime.setUpdated(row.get("updated", Instant.class));
        runtime.setCreated(row.get("created", Instant.class));
        runtime.setDescription(row.get("description", String.class));
        runtime.setMetadata(
                JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
                }));
        runtime.setScript(row.get("script", String.class));
        runtime.setDockerfile(row.get("dockerfile", String.class));
        runtime.setEnabled(row.get("enabled", Boolean.class));
        runtime.setStatus(row.get("status", String.class));
        runtime.setIcon(row.get("icon", String.class));
        runtime.setIconSize(row.get("icon_size", Integer.class));
        runtime.setLabels(
                JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
                }));
        // ADR 0097 (2026-10-27) : runtime construit par un locataire.
        runtime.setTenantId(row.get("tenant_id", String.class));
        runtime.setProjectId(row.get("project_id", String.class));
        runtime.setBase(row.get("base", String.class));
        return runtime;
    };

    public final BiFunction<Row, RowMetadata, RuntimeVersion> runtimeVersionMapper = (row, meta) -> {
        RuntimeVersion version = new RuntimeVersion();
        version.setId(row.get("id", String.class));
        version.setName(row.get("name", String.class));
        version.setTechnicalName(row.get("technical_name", String.class));
        version.setEnabled(row.get("enabled", Boolean.class));
        version.setUpdated(row.get("updated", Instant.class));
        version.setCreated(row.get("created", Instant.class));
        version.setDescription(row.get("description", String.class));
        version.setMetadata(
                JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
                }));
        version.setImage(row.get("image", String.class));
        version.setBuildId(row.get("build_id", String.class));
        return version;
    };

    private BiFunction<Row, RowMetadata, Dependency> dependencyMapper = (row, meta) -> {
        Dependency dependency = new Dependency();
        dependency.setId(row.get("id", String.class));
        dependency.setReference(row.get("reference", String.class));
        dependency.setVersion(row.get("version", String.class));
        return dependency;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Runtime> updateRuntime(Tenant tenant, Runtime runtime) {
        return this.databaseClient
                .sql("""
                        update s_system.runtime set
                        name = :name,
                        description = :description,
                        enabled = :enabled,
                        icon = :icon,
                        icon_size = :icon_size,
                        status = :status,
                        reference = :reference,
                        metadata = :metadata,
                        labels = :labels,
                        updated = :updated
                        where id = :id and coalesce(tenant_id, '') = :owner
                        """)
                .bind("name", runtime.getName())
                .bind("enabled", fromOrEmpty(runtime.isEnabled(), Boolean.class))
                .bind("icon", fromOrEmpty(runtime.getIcon(), String.class))
                .bind("icon_size", fromOrEmpty(runtime.getIconSize(), Integer.class))
                .bind("status", fromOrEmpty(runtime.getStatus(), String.class))
                .bind("reference", fromOrEmpty(runtime.getReference(), String.class))
                .bind("description", fromOrEmpty(runtime.getDescription(), String.class))
                .bind("metadata",
                        fromOrEmpty(JsonUtils.toJson(this.objectMapper, runtime.getMetadata(), new TypeReference<>() {
                        }), String.class))
                .bind("labels",
                        fromOrEmpty(JsonUtils.toJson(this.objectMapper, runtime.getLabels(), new TypeReference<>() {
                        }), String.class))
                .bind("updated", runtime.getUpdated())
                .bind("id", runtime.getId())
                // ADR 0097 : un runtime ne s'écrit que dans SON périmètre (catalogue ou locataire propriétaire).
                .bind("owner", runtime.getTenantId() == null ? "" : runtime.getTenantId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(runtime, () -> StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtime.getId())));
    }

    @Override
    public Mono<RuntimeVersion> updateRuntimeVersion(Tenant tenant, Runtime runtime, RuntimeVersion runtimeVersion) {
        return this.databaseClient
                .sql("""
                        update s_system.runtime_version set
                        name = :name,
                        description = :description,
                        metadata = :metadata,
                        updated = :updated
                        where id = :id
                        """)
                .bind("name", runtimeVersion.getName())
                .bind("description", fromOrEmpty(runtimeVersion.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(
                        JsonUtils.toJson(this.objectMapper, runtimeVersion.getMetadata(), new TypeReference<>() {
                        }), String.class))
                .bind("updated", runtimeVersion.getUpdated())
                .bind("id", runtimeVersion.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(runtimeVersion, () -> StandardErrorCodes.RUNTIMEVERSION_NOT_FOUND.getError(runtimeVersion.getId())));
    }

    @Override
    public Mono<RuntimeVersion> createVersionForRuntime(Tenant tenant, String runtimeId,
            RuntimeVersion runtimeVersion) {
        return this.databaseClient
                // Avant (audit du 2026-10-02) : « insert into runtime », sans schéma, la table du RUNTIME —
                // ni runtime_id ni enabled (NOT NULL de runtime_version) : toute création de version échouait.
                .sql("""
                        insert into s_system.runtime_version (
                            id,
                            runtime_id,
                            name,
                            technical_name,
                            enabled,
                            created,
                            description,
                            metadata,
                            updated
                        ) values (
                            :id,
                            :runtime_id,
                            :name,
                            :technical_name,
                            :enabled,
                            :created,
                            :description,
                            :metadata,
                            :updated
                        )
                        """)
                .bind("id", runtimeVersion.getId())
                .bind("runtime_id", runtimeId)
                .bind("enabled", runtimeVersion.isEnabled())
                .bind("name", runtimeVersion.getName())
                .bind("technical_name", runtimeVersion.getTechnicalName())
                .bind("created", runtimeVersion.getCreated())
                .bind("description", fromOrEmpty(runtimeVersion.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(
                        JsonUtils.toJson(this.objectMapper, runtimeVersion.getMetadata(), new TypeReference<>() {
                        }), String.class))
                .bind("updated", runtimeVersion.getUpdated())
                .then()
                .thenReturn(runtimeVersion);
    }

    @Override
    public Mono<Runtime> createRuntime(Tenant tenant, Runtime runtime) {
        return this.databaseClient
                .sql("""
                        insert into s_system.runtime (
                            id,
                            job_id,
                            script,
                            dockerfile,
                            name,
                            technical_name,
                            created,
                            description,
                            metadata,
                            updated,
                            labels,
                            enabled,
                            status,
                            tenant_id,
                            project_id,
                            base
                        ) values (
                            :id,
                            :job_id,
                            :script,
                            :dockerfile,
                            :name,
                            :technical_name,
                            :created,
                            :description,
                            :metadata,
                            :updated,
                            :labels,
                            :enabled,
                            :status,
                            :tenant_id,
                            :project_id,
                            :base
                        )
                        """)
                .bind("id", runtime.getId())
                // Ces trois colonnes étaient lues sans jamais être écrites : un runtime créé par l'API
                // perdait son script, son Dockerfile et son job (trouvé le 2026-10-02 en faisant enfin
                // tourner R2dbcRuntimeMetadataRepositoryAdapterImplIntegrationTests). Pas de tenant_id :
                // la colonne est retirée (job-updates-0.2), un runtime est global.
                .bind("job_id", fromOrEmpty(runtime.getJobId(), String.class))
                .bind("script", fromOrEmpty(runtime.getScript(), String.class))
                .bind("dockerfile", fromOrEmpty(runtime.getDockerfile(), String.class))
                .bind("name", runtime.getName())
                .bind("technical_name", runtime.getTechnicalName())
                .bind("created", runtime.getCreated())
                .bind("description", fromOrEmpty(runtime.getDescription(), String.class))
                .bind("metadata",
                        fromOrEmpty(JsonUtils.toJson(this.objectMapper, runtime.getMetadata(), new TypeReference<>() {
                        }), String.class))
                .bind("updated", runtime.getUpdated())
                .bind("labels",
                        fromOrEmpty(JsonUtils.toJson(this.objectMapper, runtime.getLabels(), new TypeReference<>() {
                        }), String.class))
                .bind("enabled", runtime.isEnabled())
                .bind("status", fromOrEmpty(runtime.getStatus(), String.class))
                .bind("tenant_id", fromOrEmpty(runtime.getTenantId(), String.class))
                .bind("project_id", fromOrEmpty(runtime.getProjectId(), String.class))
                .bind("base", fromOrEmpty(runtime.getBase(), String.class))
                .then()
                .thenReturn(runtime);
    }

    @Override
    public Mono<Void> deleteRuntimeById(Tenant tenant, String id) {
        return this.databaseClient
                // ADR 0097 : le catalogue, ou un runtime de CE locataire — jamais celui d'un autre.
                .sql("delete from s_system.runtime where id = :id and (tenant_id is null or tenant_id = :tenant_id)")
                .bind("id", id)
                .bind("tenant_id", tenant.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.RUNTIME_NOT_FOUND.getError(id)));
    }

    @Override
    public Mono<Void> deleteVersionByRuntimeIdAndRuntimeVersionId(Tenant tenant, String runtimeId, String versionId) {
        return this.databaseClient
                .sql("delete from s_system.runtime_version where id = :id and runtime_id = :runtime_id")
                .bind("id", versionId)
                .bind("runtime_id", runtimeId)
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.RUNTIMEVERSION_NOT_FOUND.getError(versionId)));
    }

    @Override
    public Mono<Void> deleteVersionByRuntimeId(Tenant tenant, String runtimeId) {
        return this.databaseClient
                // Avant : « where id = :id » avec seul runtime_id lié — erreur de liaison, 500 APRÈS la
                // suppression du runtime (RuntimeManager), versions orphelines.
                .sql("delete from s_system.runtime_version where runtime_id = :runtime_id")
                .bind("runtime_id", runtimeId)
                .then();
    }

    @Override
    public Flux<RuntimeVersion> findVersionsByRuntimeId(Tenant tenant, String runtimeId) {
        String sql = "select * from s_system.runtime_version where runtime_id = :runtime_id";
        return this.databaseClient
                .sql(sql)
                .bind("runtime_id", runtimeId)
                .map(this.runtimeVersionMapper)
                .all();
    }

    @Override
    public Mono<RuntimeVersion> findVersionByRuntimeIdAndRuntimeVersionId(Tenant tenant, String runtimeId,
            String runtimeVersionId) {
        String sql = "select * from s_system.runtime_version where id = :id and runtime_id = :runtime_id";
        return this.databaseClient
                .sql(sql)
                .bind("id", runtimeVersionId)
                .bind("runtime_id", runtimeId)
                .map(this.runtimeVersionMapper)
                .one();
    }

    @Override
    public Flux<Dependency> findDependenciesByRuntimeVersionId(Tenant tenant, String runtimeVersionId) {
        String sql = "select * from s_system.dependency where runtime_version_id = :runtime_version_id";
        return this.databaseClient
                .sql(sql)
                .bind("runtime_version_id", runtimeVersionId)
                .map(this.dependencyMapper)
                .all();
    }

    @Override
    public Mono<Void> createDependencies(Tenant tenant, String runtimeVersionId, java.util.List<Dependency> dependencies) {
        if (dependencies == null || dependencies.isEmpty()) {
            return Mono.empty();
        }
        return Flux.fromIterable(dependencies)
                .concatMap(d -> this.databaseClient
                        .sql("insert into s_system.dependency (id, runtime_version_id, reference, version) values (:id, :runtime_version_id, :reference, :version)")
                        .bind("id", d.getId())
                        .bind("runtime_version_id", runtimeVersionId)
                        .bind("reference", d.getReference())
                        .bind("version", d.getVersion())
                        .then())
                .then();
    }

    @Override
    public Mono<Void> deleteDependenciesByRuntimeVersionId(Tenant tenant, String runtimeVersionId) {
        return this.databaseClient
                .sql("delete from s_system.dependency where runtime_version_id = :runtime_version_id")
                .bind("runtime_version_id", runtimeVersionId)
                .then();
    }

    @Override
    public Mono<Void> setJobId(Tenant tenant, String runtimeId, String jobId) {
        return this.databaseClient
                .sql("update s_system.runtime set job_id = :job_id where id = :id and tenant_id = :tenant_id")
                .bind("job_id", jobId)
                .bind("id", runtimeId)
                .bind("tenant_id", tenant.getId())
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId)));
    }

    @Override
    public Mono<Long> recordVersionImage(Tenant tenant, String runtimeId, String versionId, String image, String buildId) {
        return this.databaseClient
                .sql("""
                        update s_system.runtime_version v set image = :image, build_id = :build_id, updated = :updated
                        where v.id = :id and v.runtime_id = :runtime_id
                          and exists (select 1 from s_system.runtime r where r.id = :runtime_id and r.tenant_id = :tenant_id)
                        """)
                .bind("image", image)
                .bind("build_id", buildId)
                .bind("updated", Instant.now())
                .bind("id", versionId)
                .bind("runtime_id", runtimeId)
                .bind("tenant_id", tenant.getId())
                .fetch().rowsUpdated();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Runtime> findRuntimes(Tenant tenant) {
        // ADR 0097 : le catalogue de la plateforme (tenant_id nul) et les runtimes de CE locataire.
        String sql = "select * from s_system.runtime where tenant_id is null or tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.runtimeMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Runtime> findRuntimeById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.runtime where id = :id and (tenant_id is null or tenant_id = :tenant_id)")
                .bind("id", id)
                .bind("tenant_id", tenant.getId())
                .map(this.runtimeMapper)
                .one();
    }
}
