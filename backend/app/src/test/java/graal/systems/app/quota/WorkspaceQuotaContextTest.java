package graal.systems.app.quota;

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
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F8.12 / SEC-12 (2026-10-10) sur le <strong>vrai</strong> contexte : creer ou REPRENDRE un espace de
 * travail est refuse par les quotas de ressources du locataire, comme un run — avant, l'espace etait
 * compte dans la somme mais rien ne le refusait.
 *
 * <p>La base est partagee par les tests de contexte : le locataire A porte des espaces en marche
 * d'autres tests (Standard_General_G4_v1). Les cas « refuse » posent donc un plafond de locataire bas,
 * le cas « admis » un plafond haut ; le harnais n'a pas de cluster, un espace admis echoue PLUS LOIN
 * (400 {@code INFRASTRUCTURE_NOT_FOUND}), jamais sur un quota.</p>
 */
class WorkspaceQuotaContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String WS_STOPPED = "wq-ws-arrete";
    static final MediaType WORKSPACE = MediaType.parseMediaType("application/vnd.graal.systems.v1.workspace+json");

    String admin;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                // Un espace ARRETE de 2 vCPU / 8 Gio (Standard_General_G1_v1), sur une infrastructure absente.
                "insert into s_system.workspace(id, tenant_id, created, name, description, owner, type, version, updated, infrastructure_id, instance_type, metadata, project_id, stopped) values "
                        + "('" + WS_STOPPED + "', '" + TENANT_A + "', now(), 'arrete', 'F8.12', 'c7-user-a', 'vscode', '1', now(), 'wq-infra', 'Standard_General_G1_v1', '{}', 'c7-projet-a', true) "
                        + "on conflict (id) do update set stopped = true, started = null");
        this.admin = FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.quota where id like 'wq-%'",
                "delete from s_system.workspace where id = '" + WS_STOPPED + "' or name like 'wq-%'");
    }

    private void tenantLimits(int cpus, int memoryGib) {
        FullContext.sql("insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                + "('wq-cpu', '" + TENANT_A + "', 'runs.cpu.max', 'tenant', 'tenant', 'CPU', 'F8.12', null, " + cpus + "), "
                + "('wq-memory', '" + TENANT_A + "', 'runs.memory.max', 'tenant', 'tenant', 'Memory', 'F8.12', null, " + memoryGib + ")");
    }

    private EntityExchangeResult<String> start(String id) {
        return this.client.post().uri("/api/v1/workspaces/" + id + "/start").accept(MediaType.ALL)
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A)
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> create(String name, String instanceType) {
        return this.client.post().uri("/api/v1/workspaces").accept(WORKSPACE).contentType(WORKSPACE)
                .header("Authorization", "Bearer " + this.admin).header("X-Tenant", TENANT_A)
                .bodyValue("{\"name\":\"" + name + "\",\"type\":\"vscode\",\"infrastructure_id\":\"wq-infra\","
                        + "\"instance_type\":\"" + instanceType + "\",\"project_id\":\"c7-projet-a\"}")
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("reprendre un espace arrete au-dela de runs.cpu.max → 400 QUOTA_EXCEEDED, il reste arrete")
    void resumingAboveTheTenantSumIsRefused() {
        tenantLimits(1, 100000);
        EntityExchangeResult<String> result = start(WS_STOPPED);
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("QUOTA_EXCEEDED").contains("runs.cpu.max");
        assertThat(FullContext.queryString("select stopped from s_system.workspace where id = '" + WS_STOPPED + "'")).isEqualTo("t");
    }

    @Test
    @DisplayName("reprendre au-dela de runs.memory.max → 400 QUOTA_EXCEEDED qui nomme la memoire")
    void resumingAboveTheMemorySumIsRefused() {
        tenantLimits(100000, 1);
        EntityExchangeResult<String> result = start(WS_STOPPED);
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("QUOTA_EXCEEDED").contains("runs.memory.max");
    }

    @Test
    @DisplayName("sous les plafonds : la reprise passe les quotas (et echoue plus loin, faute de cluster)")
    void resumingUnderTheSumIsNotRefusedByQuotas() {
        tenantLimits(100000, 100000);
        EntityExchangeResult<String> result = start(WS_STOPPED);
        assertThat(result.getResponseBody()).as("reponse : %s", result.getResponseBody())
                .doesNotContain("QUOTA_EXCEEDED").contains("INFRASTRUCTURE_NOT_FOUND");
        // La transaction de la reprise est annulee avec son echec : l'espace reste arrete, rien n'est compte.
        assertThat(FullContext.queryString("select stopped from s_system.workspace where id = '" + WS_STOPPED + "'")).isEqualTo("t");
    }

    @Test
    @DisplayName("creer un espace au-dela de runs.cpu.max → 400 QUOTA_EXCEEDED, aucune ligne ecrite")
    void creatingAboveTheTenantSumIsRefused() {
        tenantLimits(1, 100000);
        EntityExchangeResult<String> result = create("wq-cree-refuse", "Standard_General_G1_v1");
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("QUOTA_EXCEEDED").contains("runs.cpu.max");
        assertThat(FullContext.queryString("select count(*) from s_system.workspace where name = 'wq-cree-refuse'")).isEqualTo("0");
    }

    @Test
    @DisplayName("un espace plus gros que job.cpu.max (defaut 4 vCPU) → 400 QUOTA_EXCEEDED job.cpu.max, aucune ligne")
    void aWorkspaceLargerThanAPodIsRefused() {
        tenantLimits(100000, 100000);
        EntityExchangeResult<String> result = create("wq-trop-gros", "Standard_General_G3_v1"); // 8 vCPU
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("QUOTA_EXCEEDED").contains("job.cpu.max");
        assertThat(FullContext.queryString("select count(*) from s_system.workspace where name = 'wq-trop-gros'")).isEqualTo("0");
    }

    @Test
    @DisplayName("la periode de marche : started pose a la reprise, lue tant que l'espace tourne, vide une fois arrete")
    void theRunningPeriodIsTracked() {
        WorkspaceRepositoryAdapter workspaces = this.context.getBean(WorkspaceRepositoryAdapter.class);
        Tenant tenant = new Tenant();
        tenant.setId(TENANT_A);
        assertThat(workspaces.findRunningSince(tenant, WS_STOPPED).blockOptional()).as("arrete").isEmpty();

        Instant at = Instant.now().minus(61, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS);
        workspaces.markWorkspaceStarted(tenant, WS_STOPPED, at).block();
        assertThat(workspaces.findRunningSince(tenant, WS_STOPPED).block()).isEqualTo(at);

        workspaces.markWorkspaceStopped(tenant, WS_STOPPED, true).block();
        assertThat(workspaces.findRunningSince(tenant, WS_STOPPED).blockOptional()).isEmpty();

        // Un espace d'avant la colonne (started NULL, en marche) se compte depuis sa creation.
        FullContext.sql("update s_system.workspace set stopped = false, started = null, created = timestamp '2026-10-01 08:00:00' where id = '" + WS_STOPPED + "'");
        assertThat(workspaces.findRunningSince(tenant, WS_STOPPED).block()).isEqualTo(Instant.parse("2026-10-01T08:00:00Z"));
    }
}
