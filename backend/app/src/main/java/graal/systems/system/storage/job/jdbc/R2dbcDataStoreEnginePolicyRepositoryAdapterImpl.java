package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DataStoreEnginePolicy;
import graal.systems.system.adapter.DataStoreEnginePolicyRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * Voir {@link DataStoreEnginePolicyRepositoryAdapter} ; table du changelog {@code job-updates-2026-11-14-datastores}.
 * Clé : {@code <locataire>:<moteur>}, {@code *:<moteur>} pour le défaut (une seule ligne par couple, sans index partiel
 * sur une colonne nulle). Éditions en liste séparée par des virgules.
 */
@Service
public class R2dbcDataStoreEnginePolicyRepositoryAdapterImpl implements DataStoreEnginePolicyRepositoryAdapter {

    static final String COLUMNS = "id, engine, tenant_id, enabled, min_replicas, max_replicas, default_replicas, max_copies, editions,"
            + " licence_reference, licence_attested_by, licence_attested_at, updated";

    private final DatabaseClient databaseClient;

    @Autowired
    public R2dbcDataStoreEnginePolicyRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    static String key(String tenantId, String engine) {
        return (tenantId == null ? "*" : tenantId) + ":" + engine;
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    static DataStoreEnginePolicy map(Row row) {
        DataStoreEnginePolicy p = new DataStoreEnginePolicy();
        p.setEngine(row.get("engine", String.class));
        p.setTenantId(row.get("tenant_id", String.class));
        p.setEnabled(!Boolean.FALSE.equals(row.get("enabled", Boolean.class)));
        p.setMinReplicas(row.get("min_replicas", Integer.class));
        p.setMaxReplicas(row.get("max_replicas", Integer.class));
        p.setDefaultReplicas(row.get("default_replicas", Integer.class));
        p.setMaxCopies(row.get("max_copies", Integer.class));
        String editions = row.get("editions", String.class);
        p.setEditions(editions == null || editions.isBlank() ? new ArrayList<>()
                : new ArrayList<>(Arrays.stream(editions.split(",")).map(String::strip).filter(e -> !e.isEmpty()).toList()));
        p.setLicenceReference(row.get("licence_reference", String.class));
        p.setLicenceAttestedBy(row.get("licence_attested_by", String.class));
        p.setLicenceAttestedAt(instant(row, "licence_attested_at"));
        p.setUpdated(instant(row, "updated"));
        return p;
    }

    @Override
    public Flux<DataStoreEnginePolicy> findPolicies(String tenantId) {
        return this.databaseClient.sql("select " + COLUMNS + " from s_system.datastore_engine_policy"
                        + " where tenant_id is null or tenant_id = :tenant_id order by engine, tenant_id nulls first")
                .bind("tenant_id", tenantId == null ? "" : tenantId)
                .map((row, meta) -> map(row))
                .all();
    }

    @Override
    public Mono<DataStoreEnginePolicy> savePolicy(DataStoreEnginePolicy p) {
        List<String> editions = p.getEditions() == null ? List.of() : p.getEditions();
        return this.databaseClient.sql("insert into s_system.datastore_engine_policy (" + COLUMNS + ") values (:id, :engine, :tenant_id,"
                        + " :enabled, :min_replicas, :max_replicas, :default_replicas, :max_copies, :editions, :licence_reference,"
                        + " :licence_attested_by, :licence_attested_at, :updated)"
                        + " on conflict (id) do update set enabled = excluded.enabled, min_replicas = excluded.min_replicas,"
                        + " max_replicas = excluded.max_replicas, default_replicas = excluded.default_replicas,"
                        + " max_copies = excluded.max_copies, editions = excluded.editions, licence_reference = excluded.licence_reference,"
                        + " licence_attested_by = excluded.licence_attested_by, licence_attested_at = excluded.licence_attested_at,"
                        + " updated = excluded.updated")
                .bind("id", key(p.getTenantId(), p.getEngine()))
                .bind("engine", p.getEngine())
                .bind("tenant_id", fromOrEmpty(p.getTenantId(), String.class))
                .bind("enabled", !Boolean.FALSE.equals(p.getEnabled()))
                .bind("min_replicas", p.getMinReplicas())
                .bind("max_replicas", p.getMaxReplicas())
                .bind("default_replicas", p.getDefaultReplicas())
                .bind("max_copies", p.getMaxCopies())
                .bind("editions", String.join(",", editions))
                .bind("licence_reference", fromOrEmpty(p.getLicenceReference(), String.class))
                .bind("licence_attested_by", fromOrEmpty(p.getLicenceAttestedBy(), String.class))
                .bind("licence_attested_at", fromOrEmpty(p.getLicenceAttestedAt() == null ? null : p.getLicenceAttestedAt().atOffset(ZoneOffset.UTC),
                        OffsetDateTime.class))
                .bind("updated", (p.getUpdated() == null ? Instant.now() : p.getUpdated()).atOffset(ZoneOffset.UTC))
                .then()
                .thenReturn(p);
    }

    @Override
    public Mono<Boolean> deleteTenantPolicy(String tenantId, String engine) {
        return this.databaseClient.sql("delete from s_system.datastore_engine_policy where id = :id and tenant_id = :tenant_id")
                .bind("id", key(tenantId, engine))
                .bind("tenant_id", tenantId)
                .fetch().rowsUpdated()
                .map(n -> n > 0);
    }
}
