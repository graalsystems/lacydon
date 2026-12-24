package graal.systems.app.workspace;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import graal.systems.core.Tenant;
import graal.systems.core.Blob;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.WorkspaceSchedulerAdapter;
import graal.systems.system.domain.WorkspaceManager;
import graal.systems.system.PagedLogs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TENANT roles and workspaces (ADR 0028), in the REAL context, with the catalog
 * seeded by Liquibase (changeset {@code iam-updates-1.8-roles-espaces}). Measured on dev on 2026-10-15:
 * claire, Tenant Privileged of energie-demo, had no {@code /workspace/*} and the console refused
 * her {@code /workspace/create}.
 *
 * <p>Proven: a Tenant Developer and a Tenant Privileged CREATE a workspace (201), become
 * its Workspace Owner (read, open, file upload), but do not open a colleague's — the
 * scope remains "per workspace"; a Tenant Member creates nothing and does nothing reserved to
 * administration; uploading a file requires write access, no longer read (debt 41). The scheduler
 * is replaced for the duration of the test: the harness has no cluster.</p>
 */
class WorkspaceTenantRolesContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String WS_ALICE = "rr-ws-alice";
    static final MediaType WORKSPACE = MediaType.parseMediaType("application/vnd.graal.systems.v1.workspace+json");
    static final JsonMapper JSON = JsonMapper.builder().build();

    /** The simulated scheduler: creates without a cluster, says "running", records the uploads. */
    final List<String> uploads = new CopyOnWriteArrayList<>();
    WorkspaceManager manager;
    Object realScheduler;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('rr-dev', '" + TENANT_A + "', 'sub-rr-dev', 'rr-dev', '***************', 'rr-dev@graal.test', false, now(), now()), "
                        + "('rr-priv', '" + TENANT_A + "', 'sub-rr-priv', 'rr-priv', '***************', 'rr-priv@graal.test', false, now(), now()), "
                        + "('rr-mem', '" + TENANT_A + "', 'sub-rr-mem', 'rr-mem', '***************', 'rr-mem@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                // Tenant Developer, Tenant Privileged, Tenant Member on the tenant; rr-mem is in addition
                // Workspace READER of alice's workspace.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('rr-ra-dev', '" + TENANT_A + "', '0000-0000-0000-1003', 'rr-dev', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('rr-ra-priv', '" + TENANT_A + "', '0000-0000-0000-0002', 'rr-priv', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('rr-ra-mem', '" + TENANT_A + "', '0000-0000-0000-0003', 'rr-mem', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('rr-ra-mem-ws', '" + TENANT_A + "', '0000-0000-0000-0031', 'rr-mem', 'user', '" + WS_ALICE + "', 'workspace', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.workspace(id, tenant_id, created, name, description, owner, type, version, updated, infrastructure_id, instance_type, metadata, project_id) values "
                        + "('" + WS_ALICE + "', '" + TENANT_A + "', now(), 'rr-alice', 'rr', 'c7-user-a', 'jupyter', '1', now(), 'rr-infra', 'Standard_General_G1_v1', '{}', null) "
                        + "on conflict do nothing",
                // High caps: the context is shared, other tests leave workspaces running.
                "insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                        + "('rr-cpu', '" + TENANT_A + "', 'runs.cpu.max', 'tenant', 'tenant', 'CPU', 'rr', null, 100000), "
                        + "('rr-memory', '" + TENANT_A + "', 'runs.memory.max', 'tenant', 'tenant', 'Memory', 'rr', null, 100000) "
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
                return data.then(Mono.fromRunnable(() -> WorkspaceTenantRolesContextTest.this.uploads.add(workspace.getId())));
            }
        });
    }

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(this.manager, "workspaceSchedulerAdapter", this.realScheduler);
        FullContext.sql(
                "delete from s_iam.role_assignment where resource_type = 'workspace' and resource_id in "
                        + "(select id from s_system.workspace where name like 'rr-%')",
                "delete from s_system.workspace where name like 'rr-%'",
                "delete from s_system.quota where id like 'rr-%'");
    }

    private static String token(String subject) {
        return FullContext.userToken(FullContext.REALM_A, subject);
    }

    private EntityExchangeResult<String> create(String token, String name) {
        return create(token, name, "jupyter");
    }

    private EntityExchangeResult<String> create(String token, String name, String type) {
        return this.client.post().uri("/api/v1/workspaces").accept(WORKSPACE).contentType(WORKSPACE)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A)
                .bodyValue("{\"name\":\"" + name + "\",\"type\":\"" + type + "\",\"infrastructure_id\":\"rr-infra\","
                        + "\"instance_type\":\"Standard_General_G1_v1\"}")
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> read(String token, String id) {
        return this.client.get().uri("/api/v1/workspaces/" + id).accept(WORKSPACE)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A)
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> open(String token, String id) {
        return this.client.post().uri("/api/w/" + id + "/_session").accept(MediaType.ALL)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A)
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> upload(String token, String id) {
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("file", new ByteArrayResource("print('rr')".getBytes()) {
            @Override
            public String getFilename() {
                return "rr.py";
            }
        });
        return this.client.post().uri("/api/v1/workspaces/" + id + "/files?path=/").accept(MediaType.MULTIPART_FORM_DATA)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A)
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> get(String token, String uri) {
        return this.client.get().uri(uri).accept(MediaType.ALL)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A)
                .exchange().expectBody(String.class).returnResult();
    }

    /** What the console reads to guard its screens (GET /permissions on the tenant). */
    private List<String> tenantPermissions(String userId) {
        EntityExchangeResult<String> result = get(token("sub-a"), "/api/v1/permissions?resource_type=tenant&resource_id=" + TENANT_A
                + "&principal_type=user&principal_id=" + userId);
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(200);
        List<String> permissions = new ArrayList<>();
        JSON.readTree(result.getResponseBody()).forEach(p -> permissions.add(p.asString()));
        return permissions;
    }

    @Test
    @DisplayName("Tenant Developer: creates a workspace (201), becomes its Workspace Owner — reads, opens, uploads — but does not open alice's")
    void aTenantDeveloperCreatesAndOwnsItsWorkspace() {
        assertThat(tenantPermissions("rr-dev")).contains("/workspace/create", "/workflow/create")
                .doesNotContain("/workspace/*", "/workspace/edit", "/workspace/read");

        String dev = token("sub-rr-dev");
        EntityExchangeResult<String> created = create(dev, "rr-dev-notebook");
        assertThat(created.getStatus().value()).as("reponse: %s", created.getResponseBody()).isEqualTo(201);
        JsonNode workspace = JSON.readTree(created.getResponseBody());
        String id = workspace.path("id").asString("");
        assertThat(id).isNotBlank();
        assertThat(FullContext.queryString("select owner from s_system.workspace where id = '" + id + "'")).isEqualTo("rr-dev");
        assertThat(FullContext.queryString("select role_id from s_iam.role_assignment where resource_type = 'workspace' and resource_id = '"
                + id + "' and principal_type = 'user' and principal_id = 'rr-dev'")).isEqualTo("0000-0000-0000-0029");

        assertThat(read(dev, id).getStatus().value()).isEqualTo(200);
        EntityExchangeResult<String> opened = open(dev, id);
        assertThat(opened.getStatus().value()).as("reponse: %s", opened.getResponseBody()).isEqualTo(201);
        EntityExchangeResult<String> uploaded = upload(dev, id);
        assertThat(uploaded.getStatus().value()).as("reponse: %s", uploaded.getResponseBody()).isEqualTo(201);
        assertThat(this.uploads).containsExactly(id);

        // The scope remains per workspace (ADR 0028 §9): nothing on a colleague's workspace.
        assertThat(read(dev, WS_ALICE).getStatus().value()).isEqualTo(403);
        assertThat(open(dev, WS_ALICE).getStatus().is4xxClientError()).isTrue();
        assertThat(upload(dev, WS_ALICE).getStatus().value()).isEqualTo(403);
        assertThat(this.uploads).containsExactly(id);
    }

    @Test
    @DisplayName("Tenant Privileged (claire on dev): /workspace/create on the tenant, creates their workspaces (VS Code… RStudio); alice's workspace stays closed")
    void aTenantPrivilegedCreatesAWorkspace() {
        assertThat(tenantPermissions("rr-priv")).contains("/workspace/create", "/job/*", "/project/*")
                .doesNotContain("/workspace/*", "/workspace/edit");

        String priv = token("sub-rr-priv");
        EntityExchangeResult<String> created = create(priv, "rr-priv-vscode", "vscode");
        assertThat(created.getStatus().value()).as("reponse: %s", created.getResponseBody()).isEqualTo(201);
        String id = JSON.readTree(created.getResponseBody()).path("id").asString("");
        assertThat(open(priv, id).getStatus().value()).isEqualTo(201);
        assertThat(open(priv, WS_ALICE).getStatus().is4xxClientError()).isTrue();

        // RStudio, the 3rd type of ADR 0028: the scheduler served it, WorkspaceManager refused it
        // with a 400 "unsupported type rstudio".
        EntityExchangeResult<String> rstudio = create(priv, "rr-priv-rstudio", "rstudio");
        assertThat(rstudio.getStatus().value()).as("reponse: %s", rstudio.getResponseBody()).isEqualTo(201);
        assertThat(JSON.readTree(rstudio.getResponseBody()).path("type").asString("")).isEqualTo("rstudio");
    }

    @Test
    @DisplayName("Tenant Member: does not create a workspace (403, nothing written), reads neither the audit log nor the permission map")
    void aTenantMemberCannotCreateNorAdminister() {
        assertThat(tenantPermissions("rr-mem")).doesNotContain("/workspace/create", "/workflow/create", "/tenant/admin", "/*");

        String mem = token("sub-rr-mem");
        EntityExchangeResult<String> refused = create(mem, "rr-mem-refuse");
        assertThat(refused.getStatus().value()).as("reponse: %s", refused.getResponseBody()).isEqualTo(403);
        assertThat(refused.getResponseBody()).contains("UNAUTHORIZED");
        assertThat(FullContext.queryString("select count(*) from s_system.workspace where name = 'rr-mem-refuse'")).isEqualTo("0");

        assertThat(get(mem, "/api/v1/audit/actions").getStatus().value()).as("journal d'audit").isEqualTo(403);
        assertThat(get(mem, "/api/v1/assignments").getStatus().value()).as("tenant permission map").isEqualTo(403);
    }

    @Test
    @DisplayName("file upload: a Workspace Reader reads the workspace but uploads nothing to it (403) — uploading means writing where code runs")
    void aReaderCannotUploadIntoTheWorkspace() {
        String mem = token("sub-rr-mem");
        assertThat(read(mem, WS_ALICE).getStatus().value()).as("Workspace Reader").isEqualTo(200);
        EntityExchangeResult<String> refused = upload(mem, WS_ALICE);
        assertThat(refused.getStatus().value()).as("reponse: %s", refused.getResponseBody()).isEqualTo(403);
        assertThat(this.uploads).isEmpty();

        // The owner (alice, Tenant Administrator) still uploads there.
        assertThat(upload(token("sub-a"), WS_ALICE).getStatus().value()).isEqualTo(201);
        assertThat(this.uploads).containsExactly(WS_ALICE);
    }
}
