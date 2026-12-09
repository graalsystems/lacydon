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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les étiquettes d'un espace de travail et d'un endpoint s'écrivent VRAIMENT (2026-11-05). Avant : le contrat
 * déclarait {@code Workspace.labels} sans colonne ni champ d'entité, et l'update d'un endpoint n'écrivait pas
 * {@code labels} — un POST ou un PATCH rendait 2xx et ne gardait rien. Vrai contexte, PostgreSQL réel ;
 * l'ordonnanceur des espaces est remplacé par un double (aucun cluster dans le harnais), comme dans
 * {@code WorkspaceTenantRolesContextTest}.
 */
class LabelsAreStoredContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-projet-a";
    static final String WS = "lbl-ws";
    static final String ENDPOINT = "lbl-endpoint";
    static final MediaType WORKSPACE = MediaType.parseMediaType("application/vnd.graal.systems.v1.workspace+json");
    static final MediaType DATA_ENDPOINT = MediaType.parseMediaType("application/vnd.graal.systems.v1.endpoint+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    private WorkspaceManager manager;
    private Object realScheduler;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "delete from s_system.workspace where id = '" + WS + "' or name like 'lbl-%'",
                "delete from s_system.endpoint where id = '" + ENDPOINT + "'",
                "insert into s_system.workspace(id, tenant_id, created, name, description, owner, type, version, updated, infrastructure_id, instance_type, metadata) values "
                        + "('" + WS + "', '" + TENANT_A + "', now(), 'code', 'lbl', 'c7-user-a', 'vscode', '1', now(), 'lbl-infra', 'Standard_General_G1_v1', '{}')",
                "insert into s_system.endpoint(id, tenant_id, project_id, created, updated, name, description, owner, type, version, "
                        + "infrastructure_id, instance_type, uri, labels, metadata, model_id, model_version, replicas) values "
                        + "('" + ENDPOINT + "', '" + TENANT_A + "', '" + PROJECT_A + "', now(), now(), 'prevision', '', 'c7-user-a', 'mlflow', '1', "
                        + "'" + FullContext.ADMIN_INFRASTRUCTURE + "', 'standard', '{\"type\":\"generic\",\"path\":\"models:/lbl/1\"}', '{}', '{}', null, null, 1)",
                // Des plafonds hauts : le contexte est partagé, d'autres tests laissent des espaces en marche.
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
    @DisplayName("espace de travail : sans étiquette, `labels` absent du JSON ; un PATCH les écrit, les relit, les retire")
    void workspaceLabelsArePatched() {
        String path = "/api/v1/workspaces/" + WS;
        assertThat(get(path, WORKSPACE)).as("rien d'ajouté au JSON d'un espace sans étiquette").doesNotContain("\"labels\"");

        EntityExchangeResult<String> added = patch(path, WORKSPACE, "[{\"op\":\"add\",\"path\":\"/labels\",\"value\":{\"domaine\":\"energie\"}}]");
        assertThat(added.getStatus().value()).as("reponse : %s", added.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select labels::jsonb ->> 'domaine' from s_system.workspace where id = '" + WS + "'"))
                .as("en base").isEqualTo("energie");
        assertThat(get(path, WORKSPACE)).contains("\"labels\":{\"domaine\":\"energie\"}");

        EntityExchangeResult<String> removed = patch(path, WORKSPACE, "[{\"op\":\"remove\",\"path\":\"/labels\"}]");
        assertThat(removed.getStatus().value()).as("reponse : %s", removed.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select coalesce(labels, 'NULL') from s_system.workspace where id = '" + WS + "'"))
                .as("aucune étiquette = NULL, jamais `{}`").isEqualTo("NULL");
    }

    @Test
    @DisplayName("espace de travail : les étiquettes d'un POST sont écrites en base")
    void workspaceLabelsAreCreated() {
        EntityExchangeResult<String> created = this.client.post().uri("/api/v1/workspaces").accept(WORKSPACE).contentType(WORKSPACE)
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .bodyValue("{\"name\":\"lbl-cree\",\"type\":\"jupyter\",\"infrastructure_id\":\"lbl-infra\","
                        + "\"instance_type\":\"Standard_General_G1_v1\",\"labels\":{\"equipe\":\"prevision\"}}")
                .exchange().expectBody(String.class).returnResult();
        assertThat(created.getStatus().is2xxSuccessful()).as("reponse : %s", created.getResponseBody()).isTrue();
        assertThat(FullContext.queryString("select labels::jsonb ->> 'equipe' from s_system.workspace where name = 'lbl-cree'"))
                .as("en base").isEqualTo("prevision");

        // Supprimé par l'API, pas en SQL : la création a incrémenté `s_system.quota_current` (workspaces.max),
        // que seule la suppression du gestionnaire décrémente — sinon ce test consommerait le quota des autres.
        String id = FullContext.queryString("select id from s_system.workspace where name = 'lbl-cree'");
        this.client.delete().uri("/api/v1/workspaces/" + id).accept(WORKSPACE)
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().is2xxSuccessful();
    }

    @Test
    @DisplayName("endpoint : un PATCH /labels est écrit en base et relu (avant : 200 sans rien écrire)")
    void endpointLabelsArePatched() {
        String path = "/api/v1/projects/" + PROJECT_A + "/endpoints/" + ENDPOINT;
        EntityExchangeResult<String> added = patch(path, DATA_ENDPOINT,
                "[{\"op\":\"add\",\"path\":\"/labels/domaine\",\"value\":\"energie\"}]");
        assertThat(added.getStatus().value()).as("reponse : %s", added.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select labels::jsonb ->> 'domaine' from s_system.endpoint where id = '" + ENDPOINT + "'"))
                .as("en base").isEqualTo("energie");
        assertThat(get(path, DATA_ENDPOINT)).contains("\"domaine\":\"energie\"");
    }
}
