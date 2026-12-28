package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import graal.systems.system.PagedLogs;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.WorkspaceSchedulerAdapter;
import graal.systems.system.domain.WorkspaceManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The labels of a workspace and of an endpoint are REALLY written (2026-11-05). Before: the contract
 * declared {@code Workspace.labels} without a column or entity field, and the update of an endpoint did not write
 * {@code labels} — a POST or a PATCH returned 2xx and kept nothing. Real context, real PostgreSQL;
 * the workspace scheduler is replaced by a double (no cluster in the harness), as in
 * {@code WorkspaceTenantRolesContextTest}.
 */
class LabelsAreStoredContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-project-a";
    static final String WS = "lbl-ws";
    static final String ENDPOINT = "lbl-endpoint";
    static final String BUCKET = "lbl-bucket";
    static final MediaType WORKSPACE = MediaType.parseMediaType("application/vnd.graal.systems.v1.workspace+json");
    static final MediaType DATA_ENDPOINT = MediaType.parseMediaType("application/vnd.graal.systems.v1.endpoint+json");
    static final MediaType DATA_BUCKET = MediaType.parseMediaType("application/vnd.graal.systems.v1.bucket+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    private WorkspaceManager manager;
    private Object realScheduler;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "delete from s_system.workspace where id = '" + WS + "' or name like 'lbl-%'",
                "delete from s_system.endpoint where id = '" + ENDPOINT + "'",
                "delete from s_system.bucket where id = '" + BUCKET + "'",
                "insert into s_system.bucket(id, tenant_id, name, scope, locked, created, updated, uri, labels, metadata) values "
                        + "('" + BUCKET + "', '" + TENANT_A + "', '" + BUCKET + "', 'user', false, now(), now(), '{\"type\":\"generic\"}', '{}', '{}')",
                "insert into s_system.workspace(id, tenant_id, created, name, description, owner, type, version, updated, infrastructure_id, instance_type, metadata) values "
                        + "('" + WS + "', '" + TENANT_A + "', now(), 'code', 'lbl', 'c7-user-a', 'vscode', '1', now(), 'lbl-infra', 'Standard_General_G1_v1', '{}')",
                "insert into s_system.endpoint(id, tenant_id, project_id, created, updated, name, description, owner, type, version, "
                        + "infrastructure_id, instance_type, uri, labels, metadata, model_id, model_version, replicas) values "
                        + "('" + ENDPOINT + "', '" + TENANT_A + "', '" + PROJECT_A + "', now(), now(), 'prevision', '', 'c7-user-a', 'mlflow', '1', "
                        + "'" + FullContext.ADMIN_INFRASTRUCTURE + "', 'standard', '{\"type\":\"generic\",\"path\":\"models:/lbl/1\"}', '{}', '{}', null, null, 1)",
                // High caps: the context is shared, other tests leave workspaces running.
                "insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                        + "('lbl-cpu', '" + TENANT_A + "', 'runs.cpu.max', 'tenant', 'tenant', 'CPU', 'lbl', null, 100000), "
                        + "('lbl-memory', '" + TENANT_A + "', 'runs.memory.max', 'tenant', 'tenant', 'Memory', 'lbl', null, 100000), "
                        + "('lbl-workspaces', '" + TENANT_A + "', 'workspaces.max', 'tenant', 'tenant', 'Workspaces', 'lbl', null, 100000) "
                        + "on conflict do nothing");

        this.manager = AopTestUtils.getUltimateTargetObject(this.context.getBean(WorkspaceManager.class));
        this.realScheduler = ReflectionTestUtils.getField(this.manager, "workspaceSchedulerAdapter");
        ReflectionTestUtils.setField(this.manager, "workspaceSchedulerAdapter", new WorkspaceSchedulerAdapter() {
            @Override
            public Mono<Workspace> create(Tenant tenant, Workspace workspace) {
                return Mono.just(workspace);
            }

            @Override
            public Mono<Void> start(Tenant tenant, Workspace workspace) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> stop(Tenant tenant, Workspace workspace) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> delete(Tenant tenant, Workspace workspace) {
                return Mono.empty();
            }

            @Override
            public Mono<PagedLogs> getLogs(Tenant tenant, Workspace workspace, String cursor) {
                return Mono.empty();
            }

            @Override
            public Mono<String> findStatus(Tenant tenant, Workspace workspace) {
                return Mono.just("running");
            }

            @Override
            public Mono<Void> uploadFile(Tenant tenant, Workspace workspace, String path, Flux<Blob> data) {
                return data.then();
            }
        });
    }

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(this.manager, "workspaceSchedulerAdapter", this.realScheduler);
        FullContext.sql(
                "delete from s_iam.role_assignment where resource_type = 'workspace' and resource_id in "
                        + "(select id from s_system.workspace where name like 'lbl-%')",
                "delete from s_system.workspace where id = '" + WS + "' or name like 'lbl-%'",
                "delete from s_system.bucket where id = '" + BUCKET + "'",
                "delete from s_system.quota where id like 'lbl-%'");
    }

    private String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private EntityExchangeResult<String> patch(String path, MediaType type, String body) {
        return this.client.patch().uri(path).accept(type).contentType(PATCH)
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    private String get(String path, MediaType type) {
        return this.client.get().uri(path).accept(type)
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
    }

    @Test
    @DisplayName("workspace: without a label, `labels` absent from the JSON; a PATCH writes them, reads them back, removes them")
    void workspaceLabelsArePatched() {
        String path = "/api/v1/workspaces/" + WS;
        assertThat(get(path, WORKSPACE)).as("nothing added to the JSON of a workspace without labels").doesNotContain("\"labels\"");

        EntityExchangeResult<String> added = patch(path, WORKSPACE, "[{\"op\":\"add\",\"path\":\"/labels\",\"value\":{\"domain\":\"energie\"}}]");
        assertThat(added.getStatus().value()).as("reponse: %s", added.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select labels::jsonb ->> 'domain' from s_system.workspace where id = '" + WS + "'"))
                .as("en base").isEqualTo("energie");
        assertThat(get(path, WORKSPACE)).contains("\"labels\":{\"domain\":\"energie\"}");

        EntityExchangeResult<String> removed = patch(path, WORKSPACE, "[{\"op\":\"remove\",\"path\":\"/labels\"}]");
        assertThat(removed.getStatus().value()).as("reponse: %s", removed.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select coalesce(labels, 'NULL') from s_system.workspace where id = '" + WS + "'"))
                .as("no label = NULL, never `{}`").isEqualTo("NULL");
    }

    @Test
    @DisplayName("workspace: the labels of a POST are written to the database")
    void workspaceLabelsAreCreated() {
        EntityExchangeResult<String> created = this.client.post().uri("/api/v1/workspaces").accept(WORKSPACE).contentType(WORKSPACE)
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .bodyValue("{\"name\":\"lbl-cree\",\"type\":\"jupyter\",\"infrastructure_id\":\"lbl-infra\","
                        + "\"instance_type\":\"Standard_General_G1_v1\",\"labels\":{\"team\":\"prevision\"}}")
                .exchange().expectBody(String.class).returnResult();
        assertThat(created.getStatus().is2xxSuccessful()).as("reponse: %s", created.getResponseBody()).isTrue();
        assertThat(FullContext.queryString("select labels::jsonb ->> 'team' from s_system.workspace where name = 'lbl-cree'"))
                .as("en base").isEqualTo("prevision");

        // Deleted through the API, not in SQL: creation incremented `s_system.quota_current` (workspaces.max),
        // which only the manager's deletion decrements — otherwise this test would consume the others' quota.
        String id = FullContext.queryString("select id from s_system.workspace where name = 'lbl-cree'");
        this.client.delete().uri("/api/v1/workspaces/" + id).accept(WORKSPACE)
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().is2xxSuccessful();
    }

    @Test
    @DisplayName("endpoint: a PATCH /labels is written to the database and read back (before: 200 without writing anything)")
    void endpointLabelsArePatched() {
        String path = "/api/v1/projects/" + PROJECT_A + "/endpoints/" + ENDPOINT;
        EntityExchangeResult<String> added = patch(path, DATA_ENDPOINT,
                "[{\"op\":\"add\",\"path\":\"/labels/domain\",\"value\":\"energie\"}]");
        assertThat(added.getStatus().value()).as("reponse: %s", added.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select labels::jsonb ->> 'domain' from s_system.endpoint where id = '" + ENDPOINT + "'"))
                .as("en base").isEqualTo("energie");
        assertThat(get(path, DATA_ENDPOINT)).contains("\"domain\":\"energie\"");
    }

    @Test
    @DisplayName("endpoint and bucket: more than 255 characters of labels are kept, as for every other resource (before: 500)")
    void manyLabels() {
        String labels = IntStream.range(0, 40).mapToObj(i -> "\"label-" + i + "\":\"value-" + i + "\"").collect(Collectors.joining(",", "{", "}"));
        assertThat(labels).hasSizeGreaterThan(255);
        String body = "[{\"op\":\"add\",\"path\":\"/labels\",\"value\":" + labels + "}]";

        EntityExchangeResult<String> endpoint = patch("/api/v1/projects/" + PROJECT_A + "/endpoints/" + ENDPOINT, DATA_ENDPOINT, body);
        assertThat(endpoint.getStatus().value()).as("answer: %s", endpoint.getResponseBody()).isEqualTo(200);
        EntityExchangeResult<String> bucket = patch("/api/v1/buckets/" + BUCKET, DATA_BUCKET, body);
        assertThat(bucket.getStatus().value()).as("answer: %s", bucket.getResponseBody()).isEqualTo(200);

        for (String table : new String[]{"endpoint", "bucket"}) {
            assertThat(FullContext.queryString("select labels::jsonb ->> 'label-39' from s_system." + table + " where id = 'lbl-" + table + "'"))
                    .as(table).isEqualTo("value-39");
        }
    }
}
