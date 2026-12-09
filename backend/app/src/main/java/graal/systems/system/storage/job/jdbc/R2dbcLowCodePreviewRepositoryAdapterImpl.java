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
import graal.systems.system.LowCodePreview;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.LowCodePreviewRepositoryAdapter;
import io.r2dbc.spi.Row;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/** {@code s_system.lowcode_preview} (changelog {@code job-updates-l07-donnees}). */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcLowCodePreviewRepositoryAdapterImpl implements LowCodePreviewRepositoryAdapter {

    private final DatabaseClient databaseClient;
    private final ObjectMapper objectMapper;

    private static OffsetDateTime utc(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private LowCodePreview map(Row row) {
        LowCodePreview p = new LowCodePreview();
        p.setId(row.get("id", String.class));
        p.setJobId(row.get("job_id", String.class));
        p.setProjectId(row.get("project_id", String.class));
        p.setTaskId(row.get("task_id", String.class));
        p.setRunId(row.get("run_id", String.class));
        p.setStatus(row.get("status", String.class));
        String result = row.get("result", String.class);
        p.setResult(result == null ? null : this.objectMapper.readValue(result, new TypeReference<Map<String, Object>>() {
        }));
        p.setError(row.get("error", String.class));
        p.setOwner(row.get("owner", String.class));
        OffsetDateTime created = row.get("created", OffsetDateTime.class);
        OffsetDateTime updated = row.get("updated", OffsetDateTime.class);
        p.setCreated(created == null ? null : created.toInstant());
        p.setUpdated(updated == null ? null : updated.toInstant());
        return p;
    }

    @Override
    public Mono<LowCodePreview> create(Tenant tenant, LowCodePreview p) {
        return this.databaseClient.sql("""
                        insert into s_system.lowcode_preview(id, tenant_id, project_id, job_id, run_id, task_id, status, result, error, owner, created, updated)
                        values (:id, :tenant_id, :project_id, :job_id, :run_id, :task_id, :status, :result, :error, :owner, :created, :updated)
                        """)
                .bind("id", p.getId()).bind("tenant_id", tenant.getId()).bind("project_id", p.getProjectId())
                .bind("job_id", p.getJobId()).bind("run_id", fromOrEmpty(p.getRunId(), String.class))
                .bind("task_id", p.getTaskId()).bind("status", p.getStatus())
                .bind("result", fromOrEmpty(p.getResult() == null ? null : this.objectMapper.writeValueAsString(p.getResult()), String.class))
                .bind("error", fromOrEmpty(p.getError(), String.class)).bind("owner", fromOrEmpty(p.getOwner(), String.class))
                .bind("created", utc(p.getCreated())).bind("updated", utc(p.getUpdated()))
                .then().thenReturn(p);
    }

    @Override
    public Mono<LowCodePreview> update(Tenant tenant, LowCodePreview p) {
        return this.databaseClient.sql("""
                        update s_system.lowcode_preview set run_id = :run_id, status = :status, result = :result, error = :error, updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("run_id", fromOrEmpty(p.getRunId(), String.class)).bind("status", p.getStatus())
                .bind("result", fromOrEmpty(p.getResult() == null ? null : this.objectMapper.writeValueAsString(p.getResult()), String.class))
                .bind("error", fromOrEmpty(p.getError(), String.class)).bind("updated", utc(p.getUpdated()))
                .bind("tenant_id", tenant.getId()).bind("id", p.getId())
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(p, () -> StandardErrorCodes.PREVIEW_NOT_FOUND.getError(p.getId())));
    }

    @Override
    public Mono<LowCodePreview> findById(Tenant tenant, String jobId, String id) {
        return this.databaseClient.sql("select * from s_system.lowcode_preview where tenant_id = :tenant_id and job_id = :job_id and id = :id")
                .bind("tenant_id", tenant.getId()).bind("job_id", jobId).bind("id", id)
                .map((row, meta) -> map(row)).one();
    }

    @Override
    public Mono<LowCodePreview> findByRunId(Tenant tenant, String runId) {
        return this.databaseClient.sql("select * from s_system.lowcode_preview where tenant_id = :tenant_id and run_id = :run_id")
                .bind("tenant_id", tenant.getId()).bind("run_id", runId)
                .map((row, meta) -> map(row)).one();
    }
}
