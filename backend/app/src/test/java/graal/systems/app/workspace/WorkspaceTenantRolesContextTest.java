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
 * Les rôles de LOCATAIRE et les espaces de travail (ADR 0028), dans le VRAI contexte, avec le catalogue
 * seedé par Liquibase (changeset {@code iam-updates-1.8-roles-espaces}). Mesuré sur dev le 2026-10-15 :
 * claire, Tenant Privileged d'energie-demo, n'avait aucun {@code /workspace/*} et la console lui
 * refusait {@code /workspace/create}.
 *
 * <p>Prouvé : un Tenant Developer et un Tenant Privileged CRÉENT un espace (201), en deviennent
 * Workspace Owner (lecture, ouverture, dépôt de fichier), mais n'ouvrent pas celui d'un collègue — la
 * portée reste « par espace » ; un Tenant Member ne crée rien et ne fait rien de réservé à
 * l'administration ; déposer un fichier exige l'écriture, plus la lecture (dette 41). L'ordonnanceur
 * est remplacé le temps du test : le harnais n'a pas de cluster.</p>
 */
class WorkspaceTenantRolesContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String WS_ALICE = "rr-ws-alice";
    static final MediaType WORKSPACE = MediaType.parseMediaType("application/vnd.graal.systems.v1.workspace+json");
    static final JsonMapper JSON = JsonMapper.builder().build();

    /** L'ordonnanceur simulé : crée sans cluster, dit « running », note les dépôts. */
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
                // Tenant Developer, Tenant Privileged, Tenant Member sur le locataire ; rr-mem est en plus
                // Workspace READER de l'espace d'alice.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('rr-ra-dev', '" + TENANT_A + "', '0000-0000-0000-1003', 'rr-dev', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('rr-ra-priv', '" + TENANT_A + "', '0000-0000-0000-0002', 'rr-priv', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('rr-ra-mem', '" + TENANT_A + "', '0000-0000-0000-0003', 'rr-mem', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('rr-ra-mem-ws', '" + TENANT_A + "', '0000-0000-0000-0031', 'rr-mem', 'user', '" + WS_ALICE + "', 'workspace', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.workspace(id, tenant_id, created, name, description, owner, type, version, updated, infrastructure_id, instance_type, metadata, project_id) values "
                        + "('" + WS_ALICE + "', '" + TENANT_A + "', now(), 'rr-alice', 'rr', 'c7-user-a', 'jupyter', '1', now(), 'rr-infra', 'Standard_General_G1_v1', '{}', null) "
                        + "on conflict do nothing",
                // Des plafonds hauts : le contexte est partagé, d'autres tests laissent des espaces en marche.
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

    /** Ce que la console lit pour garder ses écrans (GET /permissions sur le locataire). */
    private List<String> tenantPermissions(String userId) {
        EntityExchangeResult<String> result = get(token("sub-a"), "/api/v1/permissions?resource_type=tenant&resource_id=" + TENANT_A
                + "&principal_type=user&principal_id=" + userId);
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(200);
        List<String> permissions = new ArrayList<>();
        JSON.readTree(result.getResponseBody()).forEach(p -> permissions.add(p.asString()));
        return permissions;
    }

    @Test
    @DisplayName("Tenant Developer : crée un espace (201), en devient Workspace Owner — lit, ouvre, dépose — mais n'ouvre pas celui d'alice")
    void aTenantDeveloperCreatesAndOwnsItsWorkspace() {
        assertThat(tenantPermissions("rr-dev")).contains("/workspace/create", "/workflow/create")
                .doesNotContain("/workspace/*", "/workspace/edit", "/workspace/read");

        String dev = token("sub-rr-dev");
        EntityExchangeResult<String> created = create(dev, "rr-dev-notebook");
        assertThat(created.getStatus().value()).as("reponse : %s", created.getResponseBody()).isEqualTo(201);
        JsonNode workspace = JSON.readTree(created.getResponseBody());
        String id = workspace.path("id").asString("");
        assertThat(id).isNotBlank();
        assertThat(FullContext.queryString("select owner from s_system.workspace where id = '" + id + "'")).isEqualTo("rr-dev");
        assertThat(FullContext.queryString("select role_id from s_iam.role_assignment where resource_type = 'workspace' and resource_id = '"
                + id + "' and principal_type = 'user' and principal_id = 'rr-dev'")).isEqualTo("0000-0000-0000-0029");

        assertThat(read(dev, id).getStatus().value()).isEqualTo(200);
        EntityExchangeResult<String> opened = open(dev, id);
        assertThat(opened.getStatus().value()).as("reponse : %s", opened.getResponseBody()).isEqualTo(201);
        EntityExchangeResult<String> uploaded = upload(dev, id);
        assertThat(uploaded.getStatus().value()).as("reponse : %s", uploaded.getResponseBody()).isEqualTo(201);
        assertThat(this.uploads).containsExactly(id);

        // La portée reste par espace (ADR 0028 §9) : rien sur l'espace d'un collègue.
        assertThat(read(dev, WS_ALICE).getStatus().value()).isEqualTo(403);
        assertThat(open(dev, WS_ALICE).getStatus().is4xxClientError()).isTrue();
        assertThat(upload(dev, WS_ALICE).getStatus().value()).isEqualTo(403);
        assertThat(this.uploads).containsExactly(id);
    }

    @Test
    @DisplayName("Tenant Privileged (claire sur dev) : /workspace/create sur le locataire, crée ses espaces (VS Code… RStudio) ; l'espace d'alice reste fermé")
    void aTenantPrivilegedCreatesAWorkspace() {
        assertThat(tenantPermissions("rr-priv")).contains("/workspace/create", "/job/*", "/project/*")
                .doesNotContain("/workspace/*", "/workspace/edit");

        String priv = token("sub-rr-priv");
        EntityExchangeResult<String> created = create(priv, "rr-priv-vscode", "vscode");
        assertThat(created.getStatus().value()).as("reponse : %s", created.getResponseBody()).isEqualTo(201);
        String id = JSON.readTree(created.getResponseBody()).path("id").asString("");
        assertThat(open(priv, id).getStatus().value()).isEqualTo(201);
        assertThat(open(priv, WS_ALICE).getStatus().is4xxClientError()).isTrue();

        // RStudio, le 3e type de l'ADR 0028 : l'ordonnanceur le servait, WorkspaceManager le refusait
        // en 400 « unsupported type rstudio ».
        EntityExchangeResult<String> rstudio = create(priv, "rr-priv-rstudio", "rstudio");
        assertThat(rstudio.getStatus().value()).as("reponse : %s", rstudio.getResponseBody()).isEqualTo(201);
        assertThat(JSON.readTree(rstudio.getResponseBody()).path("type").asString("")).isEqualTo("rstudio");
    }

    @Test
    @DisplayName("Tenant Member : ne crée pas d'espace (403, rien d'écrit), ne lit ni le journal d'audit ni la carte des droits")
    void aTenantMemberCannotCreateNorAdminister() {
        assertThat(tenantPermissions("rr-mem")).doesNotContain("/workspace/create", "/workflow/create", "/tenant/admin", "/*");

        String mem = token("sub-rr-mem");
        EntityExchangeResult<String> refused = create(mem, "rr-mem-refuse");
        assertThat(refused.getStatus().value()).as("reponse : %s", refused.getResponseBody()).isEqualTo(403);
        assertThat(refused.getResponseBody()).contains("UNAUTHORIZED");
        assertThat(FullContext.queryString("select count(*) from s_system.workspace where name = 'rr-mem-refuse'")).isEqualTo("0");

        assertThat(get(mem, "/api/v1/audit/actions").getStatus().value()).as("journal d'audit").isEqualTo(403);
        assertThat(get(mem, "/api/v1/assignments").getStatus().value()).as("carte des droits du locataire").isEqualTo(403);
    }

    @Test
    @DisplayName("dépôt de fichier : un Workspace Reader lit l'espace mais n'y dépose rien (403) — déposer, c'est écrire là où l'on exécute")
    void aReaderCannotUploadIntoTheWorkspace() {
        String mem = token("sub-rr-mem");
        assertThat(read(mem, WS_ALICE).getStatus().value()).as("Workspace Reader").isEqualTo(200);
        EntityExchangeResult<String> refused = upload(mem, WS_ALICE);
        assertThat(refused.getStatus().value()).as("reponse : %s", refused.getResponseBody()).isEqualTo(403);
        assertThat(this.uploads).isEmpty();

        // Le propriétaire (alice, Tenant Administrator) y dépose toujours.
        assertThat(upload(token("sub-a"), WS_ALICE).getStatus().value()).isEqualTo(201);
        assertThat(this.uploads).containsExactly(WS_ALICE);
    }
}
