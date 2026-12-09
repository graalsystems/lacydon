package graal.systems.ai.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.InferenceSample;
import graal.systems.ai.adapter.DriftRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static graal.systems.ai.jdbc.R2dbcLlmRepositoryAdapterImpl.instant;
import static graal.systems.ai.jdbc.R2dbcLlmRepositoryAdapterImpl.utc;
import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/** Les entrées journalisées des modèles servis ({@code db.changelog-ai-updates-0.3-drift.xml}). */
@Service
public class R2dbcDriftRepositoryAdapterImpl implements DriftRepositoryAdapter {

    private final DatabaseClient db;
    private final JsonMapper json;

    public R2dbcDriftRepositoryAdapterImpl(DatabaseClient db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    /** Lecture de rattachement seule dans {@code s_system.endpoint}. */
    @Override
    public Mono<String> endpointProject(String tenantId, String endpointId) {
        return this.db.sql("select project_id from s_system.endpoint where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", endpointId)
                .map((row, meta) -> java.util.Optional.ofNullable(row.get("project_id", String.class))).one()
                .flatMap(Mono::justOrEmpty);
    }

    @Override
    public Mono<Long> saveSamples(List<InferenceSample> samples) {
        return Flux.fromIterable(samples).concatMap(s -> this.db.sql("""
                        insert into s_ai.inference_sample(id, tenant_id, endpoint_id, project_id, ts, features, prediction)
                        values (:id, :tenant_id, :endpoint_id, :project_id, :ts, :features, :prediction)""")
                        .bind("id", s.id()).bind("tenant_id", s.tenantId()).bind("endpoint_id", s.endpointId())
                        .bind("project_id", fromOrEmpty(s.projectId(), String.class)).bind("ts", utc(s.timestamp()))
                        .bind("features", this.json.writeValueAsString(s.features()))
                        .bind("prediction", fromOrEmpty(s.prediction() == null ? null : this.json.writeValueAsString(s.prediction()), String.class))
                        .fetch().rowsUpdated())
                .reduce(0L, Long::sum);
    }

    @SuppressWarnings("unchecked")
    private InferenceSample sample(Row row) {
        String features = row.get("features", String.class);
        String prediction = row.get("prediction", String.class);
        return new InferenceSample(row.get("id", String.class), row.get("tenant_id", String.class), row.get("endpoint_id", String.class),
                row.get("project_id", String.class), instant(row, "ts"),
                features == null ? Map.of() : this.json.readValue(features, LinkedHashMap.class),
                prediction == null ? null : this.json.readValue(prediction, Object.class));
    }

    @Override
    public Flux<InferenceSample> findSamples(String tenantId, String endpointId, Instant from, Instant to, int limit) {
        return this.db.sql("""
                        select * from s_ai.inference_sample where tenant_id = :tenant_id and endpoint_id = :endpoint_id
                          and ts >= :from and ts < :to order by ts desc limit :limit""")
                .bind("tenant_id", tenantId).bind("endpoint_id", endpointId).bind("from", utc(from)).bind("to", utc(to)).bind("limit", limit)
                .map((row, meta) -> sample(row)).all();
    }
}
