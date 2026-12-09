package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les opérations {@code metrics} du contrat dans le vrai contexte (ADR 0053) : séries lues dans
 * {@code s_system.resource_usage} (somme des pods d'un relevé, cœurs et Mio), par run, job, projet,
 * espace de travail et locataire ; refus sans droit, cloisonnement entre locataires, série inconnue
 * et fenêtre illisible en 400.
 *
 * <p>alice administre le locataire A ; rita est Project Reader du projet du test et de lui seul ;
 * carole n'a aucune affectation ; bob administre le locataire B.</p>
 */
class UsageMetricsContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String TENANT_B = FullContext.TENANT_B;

    private final ObjectMapper json = new ObjectMapper();
    private String project;
    private String job;
    private String run;
    private String workspace;
    private String endpoint;
    private Instant t0;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String id = UUID.randomUUID().toString().substring(0, 8);
        this.project = "c44-projet-" + id;
        this.job = "c44-job-" + id;
        this.run = "c44-run-" + id;
        this.workspace = "c44-ws-" + id;
        this.endpoint = "c44-ep-" + id;
        this.t0 = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(10, ChronoUnit.MINUTES);
        String a = "'" + this.t0 + "'";
        String b = "'" + this.t0.plusSeconds(30) + "'";
        FullContext.sql(
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + TENANT_A + "', 'Métriques', 'c44', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                        + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                        + "('" + this.job + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', '" + this.project + "', now(), 'c44', 0, '{}', '{}', "
                        + "'" + this.job + "', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'c7-user-a', false)",
                "insert into s_system.run (id, tenant_id, project_id, job_id, name, status, created, updated) values "
                        + "('" + this.run + "', '" + TENANT_A + "', '" + this.project + "', '" + this.job + "', '#1', 'complete', now(), now())",
                "insert into s_system.workspace(id, tenant_id, created, name, description, owner, type, version, updated, infrastructure_id, instance_type, metadata, project_id) values "
                        + "('" + this.workspace + "', '" + TENANT_A + "', now(), 'ws', 'c44', 'c7-user-a', 'vscode', '1', now(), 'c44-infra', 'Standard_General_G4_v1', '{}', '" + this.project + "')",
                // Deux pods du run à chaque relevé : 250m + 750m = 1 cœur, puis 500m + 500m ; 256 Mio + 256 Mio.
                "insert into s_system.resource_usage(tenant_id, scope_type, scope_id, project_id, job_id, pod, at, cpu_millicores, memory_bytes) values "
                        + "('" + TENANT_A + "', 'run', '" + this.run + "', '" + this.project + "', '" + this.job + "', 'p1', " + a + ", 250, 268435456), "
                        + "('" + TENANT_A + "', 'run', '" + this.run + "', '" + this.project + "', '" + this.job + "', 'p2', " + a + ", 750, 268435456), "
                        + "('" + TENANT_A + "', 'run', '" + this.run + "', '" + this.project + "', '" + this.job + "', 'p1', " + b + ", 500, 268435456), "
                        + "('" + TENANT_A + "', 'run', '" + this.run + "', '" + this.project + "', '" + this.job + "', 'p2', " + b + ", 500, 268435456), "
                        + "('" + TENANT_A + "', 'workspace', '" + this.workspace + "', '" + this.project + "', null, 'w1', " + a + ", 2000, 1073741824), "
                        + "('" + TENANT_A + "', 'endpoint', 'c44-ep-" + id + "', '" + this.project + "', null, 'e1', " + a + ", 500, 1073741824)",
                "insert into s_system.endpoint(id, tenant_id, project_id, name, type, version, instance_type, owner, uri, created, updated, metadata, labels) values "
                        + "('c44-ep-" + id + "', '" + TENANT_A + "', '" + this.project + "', 'ep', 'mlflow', '1', 'Standard_General_G4_v1', 'c7-user-a', '{\"type\":\"generic\",\"path\":\"models:/m/1\"}', now(), now(), '{}', '{}')",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('c44-pr', '" + TENANT_A + "', 'sub-c44-pr', 'c44-rita', '***************', 'c44-rita@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0007', 'c44-pr', 'user', '" + this.project + "', 'project', now(), now())");
    }

    private EntityExchangeResult<String> get(String path, String token, String tenant) {
        return this.client.get().uri("/api/v1" + path)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant)
                .accept(MediaType.APPLICATION_JSON)
                .exchange().expectBody(String.class).returnResult();
    }

    private String window() {
        return "&from=" + this.t0.minusSeconds(60) + "&to=" + this.t0.plusSeconds(120);
    }

    private JsonNode ok(EntityExchangeResult<String> result) {
        assertThat(result.getStatus().value()).as(result.getResponseBody()).isEqualTo(200);
        return this.json.readTree(result.getResponseBody());
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    @Test
    @DisplayName("run : la somme des pods de chaque relevé, en cœurs puis en Mio ; job et projet agrègent")
    void runJobAndProjectSeries() {
        JsonNode cpu = ok(get("/jobs/" + this.job + "/runs/" + this.run + "/metrics?metric=cpu" + window(), alice()));
        assertThat(cpu).hasSize(2);
        assertThat(cpu.get(0).get("value").asDouble()).isEqualTo(1.0);
        assertThat(cpu.get(1).get("value").asDouble()).isEqualTo(1.0);
        assertThat(Instant.parse(cpu.get(0).get("at").asString())).isEqualTo(this.t0);

        JsonNode memory = ok(get("/jobs/" + this.job + "/runs/" + this.run + "/metrics?metric=memory" + window(), alice()));
        assertThat(memory.get(0).get("value").asDouble()).isEqualTo(512.0);

        assertThat(ok(get("/jobs/" + this.job + "/metrics?metric=cpu" + window(), alice()))).hasSize(2);
        JsonNode project = ok(get("/projects/" + this.project + "/metrics?metric=cpu" + window(), alice()));
        assertThat(project.get(0).get("value").asDouble()).as("run + espace + endpoint du projet").isEqualTo(3.5);

        String rita = FullContext.userToken(FullContext.REALM_A, "sub-c44-pr");
        assertThat(ok(get("/projects/" + this.project + "/metrics?metric=cpu" + window(), rita))).hasSize(2);
    }

    @Test
    @DisplayName("espace de travail : sa série ; sans droit 403, autre locataire 404")
    void workspaceSeriesAndRefusals() {
        JsonNode ws = ok(get("/workspaces/" + this.workspace + "/metrics?metric=cpu" + window(), alice()));
        assertThat(ws).hasSize(1);
        assertThat(ws.get(0).get("value").asDouble()).isEqualTo(2.0);

        JsonNode ep = ok(get("/projects/" + this.project + "/endpoints/" + this.endpoint + "/metrics?metric=memory" + window(), alice()));
        assertThat(ep).hasSize(1);
        assertThat(ep.get(0).get("value").asDouble()).isEqualTo(1024.0);

        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        assertThat(get("/projects/" + this.project + "/endpoints/" + this.endpoint + "/metrics?metric=cpu" + window(), carole).getStatus().value()).isEqualTo(403);
        assertThat(get("/jobs/" + this.job + "/runs/" + this.run + "/metrics?metric=cpu" + window(), carole).getStatus().value()).isEqualTo(403);
        assertThat(get("/workspaces/" + this.workspace + "/metrics?metric=cpu" + window(), carole).getStatus().value()).isEqualTo(403);

        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        assertThat(get("/jobs/" + this.job + "/runs/" + this.run + "/metrics?metric=cpu" + window(), bob, TENANT_B).getStatus().value())
                .as("le job de A n'existe pas chez B").isEqualTo(404);
        assertThat(get("/workspaces/" + this.workspace + "/metrics?metric=cpu" + window(), bob, TENANT_B).getStatus().value()).isEqualTo(404);
    }

    private EntityExchangeResult<String> get(String path, String token) {
        return get(path, token, TENANT_A);
    }

    @Test
    @DisplayName("au-delà des 7 jours de relevés fins : le cumul horaire, marqué resolution=hour ; un point fin n'a pas ce champ (octet pour octet)")
    void olderThanTheFineRetentionReadsTheHourlyRollUp() {
        Instant hour = this.t0.minus(10, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        // 2 relevés, 3000 m en tout (pic 2000) : 1,5 cœur en moyenne ; 1 Gio puis 2 Gio : 1536 Mio.
        FullContext.sql("insert into s_system.resource_usage_hourly(tenant_id, scope_kind, scope_id, hour, samples, cpu_millicores_sum, "
                + "cpu_millicores_max, memory_bytes_sum, memory_bytes_max) values ('" + TENANT_A + "', 'run', '" + this.run + "', '" + hour
                + "', 2, 3000, 2000, 3221225472, 2147483648)");
        String window = "&from=" + hour.minus(30, ChronoUnit.MINUTES) + "&to=" + hour.plus(2, ChronoUnit.HOURS);

        JsonNode cpu = ok(get("/jobs/" + this.job + "/runs/" + this.run + "/metrics?metric=cpu" + window, alice()));
        assertThat(cpu).hasSize(1);
        assertThat(Instant.parse(cpu.get(0).get("at").asString())).isEqualTo(hour);
        assertThat(cpu.get(0).get("value").asDouble()).isEqualTo(1.5);
        assertThat(cpu.get(0).get("resolution").asString()).isEqualTo("hour");
        JsonNode memory = ok(get("/jobs/" + this.job + "/runs/" + this.run + "/metrics?metric=memory" + window, alice()));
        assertThat(memory.get(0).get("value").asDouble()).isEqualTo(1536.0);

        EntityExchangeResult<String> fine = get("/jobs/" + this.job + "/runs/" + this.run + "/metrics?metric=cpu" + window(), alice());
        assertThat(ok(fine)).hasSize(2);
        assertThat(fine.getResponseBody()).as("un point des relevés fins s'écrit comme avant").doesNotContain("resolution");
    }

    @Test
    @DisplayName("locataire : réservé à /tenant/admin ; série inconnue, fenêtre illisible ou trop longue : 400")
    void tenantSeriesAndValidation() {
        JsonNode tenant = ok(get("/env/metrics?metric=cpu" + window(), alice()));
        assertThat(tenant).isNotEmpty();
        String rita = FullContext.userToken(FullContext.REALM_A, "sub-c44-pr");
        assertThat(get("/env/metrics?metric=cpu" + window(), rita).getStatus().value()).isEqualTo(403);

        assertThat(get("/jobs/" + this.job + "/runs/" + this.run + "/metrics?metric=net.rx" + window(), alice()).getStatus().value()).isEqualTo(400);
        assertThat(get("/workspaces/" + this.workspace + "/metrics?metric=cpu&from=hier", alice()).getStatus().value()).isEqualTo(400);
        assertThat(get("/workspaces/" + this.workspace + "/metrics?metric=cpu&from=2026-01-01T00:00:00Z&to=2026-03-01T00:00:00Z", alice())
                .getStatus().value()).isEqualTo(400);
        assertThat(get("/workspaces/" + this.workspace + "/metrics", alice()).getStatus().value()).as("metric manquant").isEqualTo(400);
    }
}
