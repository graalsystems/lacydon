package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0109 dans le VRAI contexte : un job LIE des connexions de son projet ({@code options.connection_bindings}).
 * L'écriture refuse une connexion d'un autre projet ou d'un autre locataire, un préfixe hors motif ou réservé (400
 * {@code JOB_INVALID}) et relit la liaison telle quelle ; au lancement, l'IDENTITÉ du job sans {@code /secret/read} sur
 * le secret de la connexion est refusée (400 {@code RUN_CONNECTION_INVALID}) avant tout objet Kubernetes, même lancé par
 * une administratrice du locataire.
 */
class ConnectionBindingsContextTest extends FullContextTest {

    static final MediaType JOB = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json");
    static final MediaType RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.jobrun+json");

    private final ObjectMapper json = new ObjectMapper();
    /**
     * Un locataire JETABLE (comme RunQuotaDefaultContextTest) : les runs que d'autres classes laissent dans le locataire
     * A épuisent son quota de vCPU, et le refus de quota passerait avant celui de la liaison.
     */
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String tenant = "cb-" + this.suffix;
    private final String realm = "cb-realm-" + this.suffix;
    private final String identity = "cb-identite-" + this.suffix;
    private final String project = "cb-projet-" + this.suffix;
    private final String other = "cb-autre-" + this.suffix;
    private final String infrastructure = "cb-infra-" + this.suffix;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String t = "'" + this.tenant + "'";
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "(" + t + ", 'standard', 'Locataire 0109', '" + this.realm + "', 'free', 'cb@graal.test', 'adr 0109', '{}', now(), now())",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + this.tenant + "-admin', " + t + ", 'sub-" + this.tenant + "', 'admin-cb', '***', 'admin-cb@graal.test', false, now(), now())",
                // Tenant Administrator (CommonRoles.TENANT_ADMINISTRATOR) de SON locataire : elle lance le job.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + this.tenant + "-ra', " + t + ", '0000-0000-0000-0001', '" + this.tenant + "-admin', 'user', " + t + ", 'tenant', now(), now())",
                // Un lecteur du projet (CommonRoles.PROJECT_READER) : il lit le job, il ne l'édite pas.
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + this.tenant + "-lecteur', " + t + ", 'sub-lecteur-" + this.tenant + "', 'lecteur-cb', '***', 'lecteur-cb@graal.test', false, now(), now())",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + this.tenant + "-ra-lecteur', " + t + ", '0000-0000-0000-0007', '" + this.tenant + "-lecteur', 'user', '"
                        + this.project + "', 'project', now(), now())",
                // L'identité du job : AUCUNE affectation, donc aucun /secret/read.
                "insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) values "
                        + "('" + this.identity + "', " + t + ", 'internal', 'runner 0109', 'identite de test', 'secret-de-test', now(), now(), '{}', '{}', false)",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', " + t + ", 'Projet lié', 'adr 0109', 'user', now(), now(), false, false, '#0a0a0a', '" + this.tenant + "-admin'), "
                        + "('" + this.other + "', " + t + ", 'Autre projet', 'adr 0109', 'user', now(), now(), false, false, '#0a0a0a', '" + this.tenant + "-admin')",
                "insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                        + "('cb-s', 1, 'cb', 1, 0, '2048MB', '10240MB') on conflict do nothing",
                // Cible « admin » : personne ne la surveille, aucun cluster n'est joint (voir FullContext).
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + this.infrastructure + "', " + t + ", 'private', 'eu-west-3', 'FR', 'Infrastructure 0109', "
                        + "'adr 0109', '{\"type\":\"admin\"}', '{}', now(), now(), '[]', '{}', false)");
    }

    @AfterEach
    void clean() {
        String t = "'" + this.tenant + "'";
        FullContext.sql(
                "delete from s_system.run where tenant_id = " + t,
                "delete from s_system.job where tenant_id = " + t,
                "delete from s_system.data_connection where tenant_id = " + t,
                "delete from s_system.data_connection where project_id = 'c7-projet-b' and name like 'cb-%'",
                "delete from s_system.secret where tenant_id = " + t,
                "delete from s_system.infrastructure where tenant_id = " + t,
                "delete from s_system.project where tenant_id = " + t,
                "delete from s_iam.role_assignment where tenant_id = " + t,
                "delete from s_iam.identity where tenant_id = " + t,
                "delete from s_iam.\"user\" where tenant_id = " + t,
                "delete from s_tenant.tenant where id = " + t);
    }

    private String alice() {
        return FullContext.userToken(this.realm, "sub-" + this.tenant);
    }

    private static String bob() {
        return FullContext.userToken(FullContext.REALM_B, "sub-b");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String tenant, MediaType type, String body) {
        var spec = this.client.method(method).uri("/api/v1" + uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant)
                .accept(MediaType.ALL);
        return (body == null ? spec : spec.contentType(type).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "null" : r.getResponseBody());
    }

    private String code(EntityExchangeResult<String> r) {
        JsonNode node = body(r);
        return node != null && node.has("code") ? node.get("code").asString() : "";
    }

    private String connection(String project, String token, String tenant, String body) {
        EntityExchangeResult<String> r = call(HttpMethod.POST, "/projects/" + project + "/connections", token, tenant, MediaType.APPLICATION_JSON, body);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(201);
        return body(r).get("id").asString();
    }

    /** Une base du projet, avec un secret lié au projet et à sa destination (créé par l'API, scellé). */
    private String database() {
        String data = Base64.getEncoder().encodeToString("mot-de-passe-0109".getBytes(StandardCharsets.UTF_8));
        EntityExchangeResult<String> s = call(HttpMethod.POST, "/secrets", alice(), this.tenant,
                MediaType.parseMediaType("application/vnd.graal.systems.v1.secret+json"),
                "{\"name\":\"cb-" + UUID.randomUUID() + "\",\"data\":\"" + data + "\",\"labels\":{\"graal.systems/project\":\""
                        + this.project + "\",\"lowcode-host\":\"pg.example.com:5432\"}}");
        assertThat(s.getStatus().value()).as(s.getResponseBody()).isEqualTo(201);
        return connection(this.project, alice(), this.tenant, "{\"name\":\"cb-base\",\"type\":\"postgresql\",\"host\":\"pg.example.com\","
                + "\"database\":\"analytics\",\"username\":\"dbt\",\"secret_id\":\"" + body(s).get("id").asString() + "\"}");
    }

    private EntityExchangeResult<String> createJob(String bindings) {
        return call(HttpMethod.POST, "/projects/" + this.project + "/jobs", alice(), this.tenant, JOB,
                "{\"name\":\"cb-job-" + UUID.randomUUID() + "\",\"identity_id\":\"" + this.identity + "\","
                        + "\"options\":{\"type\":\"bash\",\"instance_type\":\"cb-s\",\"lines\":[\"env\"],\"connection_bindings\":" + bindings + "}}");
    }

    private static String binding(String connectionId, String role, String prefix) {
        return "{\"connection_id\":\"" + connectionId + "\",\"role\":\"" + role + "\",\"prefix\":\"" + prefix + "\"}";
    }

    @Test
    @DisplayName("écriture : liaison relue telle quelle ; connexion d'un autre projet, d'un autre locataire, préfixe invalide ou réservé → 400 JOB_INVALID")
    void writeRules() {
        String base = database();
        EntityExchangeResult<String> created = createJob("[" + binding(base, "destination", "DESTINATION__POSTGRES") + "]");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isIn(200, 201);
        JsonNode stored = body(call(HttpMethod.GET, "/jobs/" + body(created).get("id").asString(), alice(), this.tenant, JOB, null)).get("options");
        JsonNode bound = stored.get("connection_bindings");
        assertThat(bound.size()).isEqualTo(1);
        assertThat(bound.get(0).get("connection_id").asString()).isEqualTo(base);
        assertThat(bound.get(0).get("role").asString()).isEqualTo("destination");
        assertThat(bound.get(0).get("prefix").asString()).isEqualTo("DESTINATION__POSTGRES");
        assertThat(stored.path("connections").isEmpty()).as("une liaison ne réécrit pas options.connections").isTrue();
        // Sans liaison, le champ n'apparaît pas (NON_EMPTY : la réponse d'avant, octet pour octet).
        EntityExchangeResult<String> unbound = createJob("[]");
        assertThat(unbound.getStatus().value()).as(unbound.getResponseBody()).isIn(200, 201);
        assertThat(body(call(HttpMethod.GET, "/jobs/" + body(unbound).get("id").asString(), alice(), this.tenant, JOB, null))
                .get("options").has("connection_bindings")).isFalse();

        String elsewhere = connection(this.other, alice(), this.tenant,
                "{\"name\":\"cb-api\",\"type\":\"http\",\"base_url\":\"https://api.example.com\",\"auth_type\":\"none\"}");
        String foreign = connection("c7-projet-b", bob(), FullContext.TENANT_B,
                "{\"name\":\"cb-api-b\",\"type\":\"http\",\"base_url\":\"https://api.example.com\",\"auth_type\":\"none\"}");
        for (String refused : new String[]{binding(elsewhere, "source", "API"), binding(foreign, "source", "API"),
                binding(base, "source", "minuscule"), binding(base, "source", "AWS"), binding(base, "lecture", "PG"),
                binding(base, "source", "PG") + "," + binding(base, "destination", "PG_COPIE")}) {
            EntityExchangeResult<String> r = createJob("[" + refused + "]");
            assertThat(r.getStatus().value()).as(refused + " → " + r.getResponseBody()).isEqualTo(400);
            assertThat(code(r)).as(r.getResponseBody()).isEqualTo("JOB_INVALID");
            assertThat(r.getResponseBody()).contains("connection_bindings");
        }
        assertThat(FullContext.queryString("select count(*)::text from s_system.job where project_id = '" + this.project + "'"))
                .as("seuls les deux jobs valides sont écrits").isEqualTo("2");
    }

    @Test
    @DisplayName("PATCH par un lecteur du projet : 403 du droit d'éditer AVANT toute lecture des connexions liées (pas 400 JOB_INVALID)")
    void bindingsAreReadAfterTheEditRight() {
        EntityExchangeResult<String> created = createJob("[]");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isIn(200, 201);
        String job = body(created).get("id").asString();
        String elsewhere = connection(this.other, alice(), this.tenant,
                "{\"name\":\"cb-api\",\"type\":\"http\",\"base_url\":\"https://api.example.com\",\"auth_type\":\"none\"}");
        String reader = FullContext.userToken(this.realm, "sub-lecteur-" + this.tenant);
        assertThat(call(HttpMethod.GET, "/jobs/" + job, reader, this.tenant, JOB, null).getStatus().value())
                .as("le lecteur lit le job").isEqualTo(200);
        String patch = "[{\"op\":\"add\",\"path\":\"/options/connection_bindings\",\"value\":[" + binding(elsewhere, "source", "API") + "]}]";
        EntityExchangeResult<String> r = call(HttpMethod.PATCH, "/jobs/" + job, reader, this.tenant,
                MediaType.parseMediaType("application/json-patch+json"), patch);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(403);
        assertThat(r.getResponseBody()).doesNotContain("connection_bindings").doesNotContain(elsewhere);
        // Le même PATCH par l'administratrice : c'est bien la liaison qui est refusée, après le droit.
        EntityExchangeResult<String> admin = call(HttpMethod.PATCH, "/jobs/" + job, alice(), this.tenant,
                MediaType.parseMediaType("application/json-patch+json"), patch);
        assertThat(admin.getStatus().value()).as(admin.getResponseBody()).isEqualTo(400);
        assertThat(code(admin)).isEqualTo("JOB_INVALID");
    }

    @Test
    @DisplayName("lancement : l'identité du job n'a pas /secret/read sur le secret de la connexion → 400 RUN_CONNECTION_INVALID, même lancé par l'administratrice")
    void launchIsDecidedByTheIdentityOfTheJob() {
        String base = database();
        EntityExchangeResult<String> created = createJob("[" + binding(base, "source", "SOURCE_PG") + "]");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isIn(200, 201);
        String job = body(created).get("id").asString();

        EntityExchangeResult<String> run = call(HttpMethod.POST, "/jobs/" + job + "/runs", alice(), this.tenant, RUN,
                "{\"infrastructure_id\":\"" + this.infrastructure + "\"}");
        assertThat(run.getStatus().value()).as(run.getResponseBody()).isEqualTo(400);
        assertThat(code(run)).as(run.getResponseBody()).isEqualTo("RUN_CONNECTION_INVALID");
        assertThat(run.getResponseBody()).contains("connection_bindings[0]").contains("/secret/read").contains(this.identity)
                .doesNotContain("mot-de-passe-0109");
    }
}
