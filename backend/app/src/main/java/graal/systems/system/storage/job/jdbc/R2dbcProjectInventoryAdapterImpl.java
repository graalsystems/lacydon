package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.adapter.ProjectInventoryAdapter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The names of the objects of a tenant, and what a project holds, read from {@code s_system} (ADR 0137). */
@Service
public class R2dbcProjectInventoryAdapterImpl implements ProjectInventoryAdapter {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PROJECT_LABEL = "graal.systems/project";

    /** kind of a reference, table, and the column that holds the project (or null). */
    private static final List<String[]> NAMED = List.of(
            // Only the jobs of users are definitions; the platform's own are never cited under this kind.
            new String[]{"job", "job", "project_id"},
            new String[]{"workflow", "workflow", "project_id"},
            new String[]{"connection", "data_connection", "project_id"},
            new String[]{"trigger", "run_trigger", "project_id"},
            new String[]{"project", "project", "id"},
            new String[]{"bucket", "bucket", null},
            new String[]{"stream", "stream", null},
            new String[]{"datawarehouse", "datawarehouse", null},
            new String[]{"datastore", "datastore", "project_id"},
            new String[]{"infrastructure", "infrastructure", null},
            new String[]{"device", "device", null},
            new String[]{"endpoint", "endpoint", "project_id"},
            new String[]{"workspace", "workspace", "project_id"},
            new String[]{"experiment", "experiment", "project_id"},
            new String[]{"model", "model", null},
            new String[]{"runtime", "runtime", "project_id"},
            new String[]{"kerberos-realm", "kerberos_realm", null},
            new String[]{"kerberos-identity", "kerberos_identity", "project_id"},
            new String[]{"session", "session", "project_id"},
            new String[]{"graph", "graph", null});

    /** What a project holds besides its definitions: kind, table, condition. */
    private static final List<String[]> HELD = List.of(
            new String[]{"run", "run", ""},
            new String[]{"workflow_run", "workflow_run", ""},
            new String[]{"system_job", "job", " and scope <> 'user'"},
            new String[]{"workspace", "workspace", ""},
            new String[]{"endpoint", "endpoint", ""},
            new String[]{"experiment", "experiment", ""},
            new String[]{"experiment_run", "experiment_run", ""},
            new String[]{"datastore", "datastore", ""},
            new String[]{"kerberos_identity", "kerberos_identity", ""},
            new String[]{"session", "session", ""},
            new String[]{"lowcode_preview", "lowcode_preview", ""});

    private final DatabaseClient databaseClient;

    @Autowired
    public R2dbcProjectInventoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    @Override
    public Flux<Entry> entries(Tenant tenant) {
        StringBuilder sql = new StringBuilder();
        for (String[] named : NAMED) {
            String kind = "job".equals(named[1]) ? "case when scope = 'user' then 'job' else 'system-job' end" : "'" + named[0] + "'";
            sql.append("select ").append(kind).append(" as kind, id, name, ")
                    .append(named[2] == null ? "cast(null as text)" : named[2]).append(" as project_id from s_system.")
                    .append(named[1]).append(" where tenant_id = :tenant union all ");
        }
        // An instance type is a name of the platform's catalogue, the same for every tenant.
        sql.append("select 'instance-type' as kind, id, id as name, cast(null as text) as project_id from s_system.instance_type");
        Flux<Entry> named = this.databaseClient.sql(sql.toString())
                .bind("tenant", tenant.getId())
                .map((row, meta) -> new Entry(row.get("kind", String.class), row.get("id", String.class),
                        row.get("name", String.class), row.get("project_id", String.class)))
                .all();
        // A secret is bound to its project by a label: the value itself is never read.
        Flux<Entry> secrets = this.databaseClient.sql("select id, name, labels from s_system.secret where tenant_id = :tenant")
                .bind("tenant", tenant.getId())
                .map((row, meta) -> new Entry("secret", row.get("id", String.class), row.get("name", String.class),
                        boundProject(row.get("labels", String.class))))
                .all();
        return Flux.concat(named, secrets);
    }

    private static String boundProject(String labels) {
        if (labels == null || labels.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(labels).path(PROJECT_LABEL).asString(null);
        } catch (JacksonException e) {
            return null;
        }
    }

    @Override
    public Mono<Map<String, Integer>> heldByProject(Tenant tenant, String projectId) {
        StringBuilder sql = new StringBuilder();
        for (String[] held : HELD) {
            sql.append(sql.isEmpty() ? "" : " union all ").append("select '").append(held[0])
                    .append("' as kind, count(*) as total from s_system.").append(held[1])
                    .append(" where tenant_id = :tenant and project_id = :project").append(held[2]);
        }
        return this.databaseClient.sql(sql.toString())
                .bind("tenant", tenant.getId())
                .bind("project", projectId)
                .map((row, meta) -> Map.entry(row.get("kind", String.class), row.get("total", Long.class).intValue()))
                .all()
                .filter(e -> e.getValue() > 0)
                .collect(TreeMap::new, (map, e) -> map.put(e.getKey(), e.getValue()));
    }
}
