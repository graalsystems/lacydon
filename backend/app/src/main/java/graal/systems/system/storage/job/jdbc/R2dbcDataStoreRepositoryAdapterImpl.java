package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.NothingWrittenException;
import graal.systems.core.Tenant;
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreEndpoint;
import graal.systems.system.DataStoreOptions;
import graal.systems.system.DataStoreReplication;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.DataStoreRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * Voir {@link DataStoreRepositoryAdapter} ; table du changelog {@code job-updates-2026-11-14-datastores}. Options,
 * adresses et labels en JSON (le mapper de l'application, ses mixins compris) ; les secrets ne sont que des
 * IDENTIFIANTS du coffre ({@code read_secret_id}, {@code write_secret_id}), jamais des valeurs.
 */
@Service
public class R2dbcDataStoreRepositoryAdapterImpl implements DataStoreRepositoryAdapter {

    static final String COLUMNS = "id, tenant_id, name, description, project_id, infrastructure_id, engine, family, instance_type,"
            + " storage_size, storage_class, replicas, copies, options, version, endpoints, tls_certificate, owner, labels,"
            + " read_secret_id, write_secret_id, admin_secret_id, stopped, created, updated";

    private final DatabaseClient databaseClient;
    private final ObjectMapper objectMapper;

    @Autowired
    public R2dbcDataStoreRepositoryAdapterImpl(DatabaseClient databaseClient, ObjectMapper objectMapper) {
        this.databaseClient = databaseClient;
        this.objectMapper = objectMapper;
    }

    private static OffsetDateTime utc(Instant instant) {
        return (instant == null ? Instant.now() : instant).atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    DataStore map(Row row) {
        DataStore d = new DataStore();
        d.setId(row.get("id", String.class));
        d.setName(row.get("name", String.class));
        d.setDescription(row.get("description", String.class));
        d.setProjectId(row.get("project_id", String.class));
        d.setInfrastructureId(row.get("infrastructure_id", String.class));
        d.setEngine(row.get("engine", String.class));
        d.setFamily(row.get("family", String.class));
        d.setInstanceType(row.get("instance_type", String.class));
        d.setStorageSize(row.get("storage_size", String.class));
        d.setStorageClass(row.get("storage_class", String.class));
        d.setReplication(new DataStoreReplication(row.get("replicas", Integer.class), row.get("copies", Integer.class)));
        String options = row.get("options", String.class);
        if (options != null && !options.isBlank()) {
            d.setOptions(this.objectMapper.readValue(options, DataStoreOptions.class));
        }
        d.setVersion(row.get("version", String.class));
        String endpoints = row.get("endpoints", String.class);
        d.setEndpoints(endpoints == null || endpoints.isBlank() ? new ArrayList<>()
                : new ArrayList<>(this.objectMapper.readValue(endpoints, new TypeReference<List<DataStoreEndpoint>>() {
        })));
        d.setTlsCertificate(row.get("tls_certificate", String.class));
        d.setOwner(row.get("owner", String.class));
        String labels = row.get("labels", String.class);
        d.setLabels(labels == null || labels.isBlank() ? new HashMap<>()
                : new HashMap<>(this.objectMapper.readValue(labels, new TypeReference<Map<String, String>>() {
        })));
        d.setReadSecretId(row.get("read_secret_id", String.class));
        d.setWriteSecretId(row.get("write_secret_id", String.class));
        d.setAdminSecretId(row.get("admin_secret_id", String.class));
        d.setStopped(Boolean.TRUE.equals(row.get("stopped", Boolean.class)));
        d.setCreated(instant(row, "created"));
        d.setUpdated(instant(row, "updated"));
        return d;
    }

    @Override
    public Flux<DataStore> findDataStores(Tenant tenant) {
        return this.databaseClient.sql("select " + COLUMNS + " from s_system.datastore where tenant_id = :tenant_id order by created, id")
                .bind("tenant_id", tenant.getId())
                .map((row, meta) -> map(row))
                .all();
    }

    @Override
    public Mono<DataStore> findDataStoreById(Tenant tenant, String id) {
        return this.databaseClient.sql("select " + COLUMNS + " from s_system.datastore where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map((row, meta) -> map(row))
                .one();
    }

    @Override
    public Flux<DataStore> findRunningDataStores(Tenant tenant) {
        return this.databaseClient.sql("select " + COLUMNS + " from s_system.datastore where tenant_id = :tenant_id and not stopped")
                .bind("tenant_id", tenant.getId())
                .map((row, meta) -> map(row))
                .all();
    }

    @Override
    public Mono<DataStore> createDataStore(Tenant tenant, DataStore d) {
        return bind(this.databaseClient.sql("insert into s_system.datastore (" + COLUMNS + ") values (:id, :tenant_id, :name,"
                        + " :description, :project_id, :infrastructure_id, :engine, :family, :instance_type, :storage_size,"
                        + " :storage_class, :replicas, :copies, :options, :version, :endpoints, :tls_certificate, :owner, :labels,"
                        + " :read_secret_id, :write_secret_id, :admin_secret_id, :stopped, :created, :updated)"), tenant, d)
                .bind("infrastructure_id", fromOrEmpty(d.getInfrastructureId(), String.class))
                .bind("engine", d.getEngine())
                .bind("family", fromOrEmpty(d.getFamily(), String.class))
                .bind("owner", fromOrEmpty(d.getOwner(), String.class))
                .bind("created", utc(d.getCreated()))
                .then()
                .thenReturn(d);
    }

    @Override
    public Mono<DataStore> updateDataStore(Tenant tenant, DataStore d) {
        return bind(this.databaseClient.sql("update s_system.datastore set name = :name, description = :description,"
                        + " project_id = :project_id, instance_type = :instance_type, storage_size = :storage_size,"
                        + " storage_class = :storage_class, replicas = :replicas, copies = :copies, options = :options, version = :version,"
                        + " endpoints = :endpoints, tls_certificate = :tls_certificate, labels = :labels, read_secret_id = :read_secret_id,"
                        + " write_secret_id = :write_secret_id, admin_secret_id = :admin_secret_id, stopped = :stopped, updated = :updated"
                        + " where tenant_id = :tenant_id and id = :id"), tenant, d)
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(d, () -> StandardErrorCodes.DATASTORE_NOT_FOUND.getError(d.getId())));
    }

    private DatabaseClient.GenericExecuteSpec bind(DatabaseClient.GenericExecuteSpec spec, Tenant tenant, DataStore d) {
        return spec
                .bind("id", d.getId())
                .bind("tenant_id", tenant.getId())
                .bind("name", d.getName())
                .bind("description", fromOrEmpty(d.getDescription(), String.class))
                .bind("project_id", fromOrEmpty(d.getProjectId(), String.class))
                .bind("instance_type", fromOrEmpty(d.getInstanceType(), String.class))
                .bind("storage_size", fromOrEmpty(d.getStorageSize(), String.class))
                .bind("storage_class", fromOrEmpty(d.getStorageClass(), String.class))
                .bind("replicas", d.wantedReplicas())
                .bind("copies", d.wantedCopies())
                .bind("options", fromOrEmpty(d.getOptions() == null ? null : this.objectMapper.writeValueAsString(d.getOptions()), String.class))
                .bind("version", fromOrEmpty(d.getVersion(), String.class))
                .bind("endpoints", this.objectMapper.writeValueAsString(d.getEndpoints() == null ? List.of() : d.getEndpoints()))
                .bind("tls_certificate", fromOrEmpty(d.getTlsCertificate(), String.class))
                .bind("labels", this.objectMapper.writeValueAsString(d.getLabels() == null ? Map.of() : d.getLabels()))
                .bind("read_secret_id", fromOrEmpty(d.getReadSecretId(), String.class))
                .bind("write_secret_id", fromOrEmpty(d.getWriteSecretId(), String.class))
                .bind("admin_secret_id", fromOrEmpty(d.getAdminSecretId(), String.class))
                .bind("stopped", d.isStopped())
                .bind("updated", utc(d.getUpdated()));
    }

    @Override
    public Mono<Void> deleteDataStore(Tenant tenant, String id) {
        return this.databaseClient.sql("delete from s_system.datastore where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .then();
    }

    @Override
    public Mono<Void> markDataStoreStopped(Tenant tenant, String id, boolean stopped) {
        return this.databaseClient.sql("update s_system.datastore set stopped = :stopped where tenant_id = :tenant_id and id = :id")
                .bind("stopped", stopped)
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .then();
    }
}
