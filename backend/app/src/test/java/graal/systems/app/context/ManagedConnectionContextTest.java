package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import graal.systems.system.DataWarehouse;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.ManagedResource;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.port.ManagedConnectionsInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0108 dans le vrai contexte (base réelle, routes, coffre) — le cas du 2026-11-04 : la connexion
 * {@code c360-base} vers l'entrepôt géré {@code c360-analytics-graal} :
 * <ol>
 *   <li>(B) l'entrepôt géré d'un projet reçoit SA connexion de la plateforme, liée dans les deux sens, avec un secret
 *       scellé jamais rendu ; le rattrapage rejoué ne la duplique pas ; elle ne se supprime pas tant que l'entrepôt vit ;</li>
 *   <li>(A) une connexion qui désigne l'entrepôt GÉRÉ ({@code data_warehouse_id}) passe la garde de destination par la
 *       politique de l'entrepôt (le refus porte sur la résolution du nom du Service, absent du harnais : la garde
 *       {@code allowed-cidrs} n'est plus en cause) ; le MÊME hôte sans référence reste « host is not allowed » ; un AUTRE
 *       locataire qui donne l'identifiant de l'entrepôt reçoit 400 {@code DATAWAREHOUSE_NOT_FOUND}.</li>
 * </ol>
 */
class ManagedConnectionContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String TENANT_B = FullContext.TENANT_B;

    private final ObjectMapper json = new ObjectMapper();
    private String project;
    private String projectB;
    private DataWarehouse warehouse;
    private String serviceHost;

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String bob() {
        return FullContext.userToken(FullContext.REALM_B, "sub-b");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String tenant, String type, String body) {
        var spec = this.client.method(method).uri("/api/v1" + uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant)
                .accept(MediaType.ALL);
        return (body == null ? spec : spec.contentType(MediaType.parseMediaType(type)).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String body) {
        return call(method, uri, token, TENANT_A, "application/json", body);
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "null" : r.getResponseBody());
    }

    private String secret(String token, String tenant, String labels) {
        String data = Base64.getEncoder().encodeToString(("genere-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
        EntityExchangeResult<String> r = call(HttpMethod.POST, "/secrets", token, tenant, "application/vnd.graal.systems.v1.secret+json",
                "{\"name\":\"adr0105-" + UUID.randomUUID() + "\",\"data\":\"" + data + "\",\"labels\":{" + labels + "}}");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(201);
        return body(r).get("id").asString();
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.project = "adr0105-projet-" + UUID.randomUUID();
        this.projectB = "adr0105-projet-b-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + TENANT_A + "', 'client360', 'adr 0105', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.projectB + "', '" + TENANT_B + "', 'autre', 'adr 0105', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-b')");

        // L'entrepôt GÉRÉ tel que le déploiement le laisse : hôte du Service, compte en lecture seule, son secret scellé.
        String id = UUID.randomUUID().toString();
        this.serviceHost = "dw-" + Utils.sig40(id) + ".graal-c360.svc";
        PostgreSQLOptions options = new PostgreSQLOptions();
        options.setHost(this.serviceHost);
        options.setPort(5432);
        options.setDatabase("analytics");
        DataWarehouse dw = new DataWarehouse();
        dw.setId(id);
        dw.setName("c360-analytics-graal");
        dw.setType("managed");
        dw.setVersion("unknown");
        dw.setOwner("c7-user-a");
        dw.setOptions(options);
        dw.setUsername("graal_ro");
        dw.setPassword(secret(alice(), TENANT_A, "\"datawarehouse\":\"" + id + "\""));
        dw.setCreated(Instant.now());
        dw.setUpdated(Instant.now());
        dw.getLabels().put(LowCodeCredentials.PROJECT_LABEL, this.project);
        this.warehouse = this.context.getBean(DataWarehouseRepositoryAdapter.class).createDataWarehouse(tenant(TENANT_A), dw).block();
    }

    private ManagedConnectionsInputPort managed() {
        return this.context.getBean(ManagedConnectionsInputPort.class);
    }

    @Test
    @DisplayName("(B) l'entrepôt géré reçoit sa connexion, liée dans les deux sens ; secret jamais rendu ; rattrapage idempotent ; suppression gardée")
    void theManagedWarehouseHasItsConnection() {
        String connectionId = managed().ensure(tenant(TENANT_A), this.warehouse).block().getId();
        assertThat(managed().connectionIdOf(tenant(TENANT_A), ManagedResource.DATAWAREHOUSE, this.warehouse.getId()).block())
                .as("la ressource dit sa connexion").isEqualTo(connectionId);

        EntityExchangeResult<String> read = call(HttpMethod.GET, "/projects/" + this.project + "/connections/" + connectionId, alice(), null);
        assertThat(read.getStatus().value()).as(read.getResponseBody()).isEqualTo(200);
        JsonNode c = body(read);
        assertThat(c.get("data_warehouse_id").asString()).as("la connexion dit sa ressource").isEqualTo(this.warehouse.getId());
        assertThat(c.get("managed").asBoolean()).isTrue();
        assertThat(c.get("type").asString()).isEqualTo("postgresql");
        assertThat(c.get("host").asString()).isEqualTo(this.serviceHost);
        assertThat(c.get("username").asString()).isEqualTo("graal_ro");
        assertThat(c.get("secret_id").asString()).isNotBlank().isNotEqualTo(this.warehouse.getPassword());
        assertThat(read.getResponseBody()).doesNotContain("genere-");

        // Rejoué (le rattrapage fait la même chose par ressource) : la même ligne, l'index unique de la vraie base tient.
        assertThat(managed().ensure(tenant(TENANT_A), this.warehouse).block().getId()).isEqualTo(connectionId);
        JsonNode list = body(call(HttpMethod.GET, "/projects/" + this.project + "/connections", alice(), null));
        assertThat(list.findValuesAsString("data_warehouse_id")).containsExactly(this.warehouse.getId());

        // La connexion de la plateforme ne change que de nom ; elle ne se supprime pas tant que l'entrepôt vit.
        EntityExchangeResult<String> hostPatch = call(HttpMethod.PATCH, "/projects/" + this.project + "/connections/" + connectionId, alice(),
                TENANT_A, "application/json-patch+json", "[{\"op\":\"replace\",\"path\":\"/host\",\"value\":\"10.0.0.1\"}]");
        assertThat(hostPatch.getStatus().value()).isEqualTo(400);
        EntityExchangeResult<String> rename = call(HttpMethod.PATCH, "/projects/" + this.project + "/connections/" + connectionId, alice(),
                TENANT_A, "application/json-patch+json", "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"entrepot analytique\"}]");
        assertThat(rename.getStatus().value()).as(rename.getResponseBody()).isEqualTo(200);
        assertThat(body(rename).get("name").asString()).isEqualTo("entrepot analytique");
        assertThat(call(HttpMethod.DELETE, "/projects/" + this.project + "/connections/" + connectionId, alice(), null).getStatus().value())
                .isEqualTo(400);

        // L'entrepôt part : sa connexion aussi.
        managed().forget(tenant(TENANT_A), ManagedResource.DATAWAREHOUSE, this.warehouse.getId()).block();
        assertThat(call(HttpMethod.GET, "/projects/" + this.project + "/connections/" + connectionId, alice(), null).getStatus().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("(A) data_warehouse_id : la politique de l'entrepôt géré, plus allowed-cidrs ; même hôte sans référence et autre locataire refusés")
    void aConnectionToTheManagedWarehouseIsJoinedByItsPolicy() {
        String base = "/projects/" + this.project + "/connections";
        String userSecret = secret(alice(), TENANT_A, "\"graal.systems/project\":\"" + this.project + "\",\"lowcode-host\":\"" + this.serviceHost + ":5432\"");

        // La connexion « c360-base » : utilisateur dbt, SON secret, l'entrepôt désigné — l'hôte reçu est remplacé.
        EntityExchangeResult<String> linked = call(HttpMethod.POST, base, alice(), "{\"name\":\"c360-base\",\"type\":\"postgresql\","
                + "\"host\":\"ignored.example.com\",\"database\":\"analytics\",\"username\":\"dbt\",\"secret_id\":\"" + userSecret
                + "\",\"data_warehouse_id\":\"" + this.warehouse.getId() + "\"}");
        assertThat(linked.getStatus().value()).as(linked.getResponseBody()).isEqualTo(201);
        assertThat(body(linked).get("host").asString()).isEqualTo(this.serviceHost);
        assertThat(body(linked).has("managed")).as("connexion d'utilisateur").isFalse();
        EntityExchangeResult<String> test = call(HttpMethod.POST, base + "/" + body(linked).get("id").asString() + "/test", alice(), null);
        assertThat(test.getStatus().value()).as(test.getResponseBody()).isEqualTo(400);
        assertThat(test.getResponseBody())
                .as("la garde de destination de l'entrepôt GÉRÉ, seul le nom du Service manque au harnais")
                .contains("host cannot be resolved").doesNotContain("allowed-cidrs").doesNotContain("host is not allowed");

        // Le MÊME hôte sans référence : la garde anti-SSRF entière.
        EntityExchangeResult<String> plain = call(HttpMethod.POST, base, alice(), "{\"name\":\"meme-hote\",\"type\":\"postgresql\",\"host\":\""
                + this.serviceHost + "\",\"database\":\"analytics\",\"username\":\"dbt\",\"secret_id\":\"" + userSecret + "\"}");
        assertThat(plain.getStatus().value()).as(plain.getResponseBody()).isEqualTo(201);
        EntityExchangeResult<String> refused = call(HttpMethod.POST, base + "/" + body(plain).get("id").asString() + "/test", alice(), null);
        assertThat(refused.getStatus().value()).isEqualTo(400);
        assertThat(refused.getResponseBody()).contains("host is not allowed").contains("allowed-cidrs");

        // Un AUTRE locataire qui donne l'identifiant de l'entrepôt de A : il n'existe pas chez lui.
        String secretB = secret(bob(), TENANT_B, "\"graal.systems/project\":\"" + this.projectB + "\",\"lowcode-host\":\"" + this.serviceHost + ":5432\"");
        EntityExchangeResult<String> crossTenant = call(HttpMethod.POST, "/projects/" + this.projectB + "/connections", bob(), TENANT_B,
                "application/json", "{\"name\":\"vol\",\"type\":\"postgresql\",\"database\":\"analytics\",\"username\":\"dbt\",\"secret_id\":\""
                        + secretB + "\",\"data_warehouse_id\":\"" + this.warehouse.getId() + "\"}");
        // 400 nommé, comme un bucket_id inconnu dans un corps : la référence n'existe pas dans CE locataire.
        assertThat(crossTenant.getStatus().value()).as(crossTenant.getResponseBody()).isEqualTo(400);
        assertThat(body(crossTenant).get("code").asString()).isEqualTo("DATAWAREHOUSE_NOT_FOUND");

        // Une connexion utilisateur ne déclare ni trino, ni kafka, ni pulsar : graal les crée.
        EntityExchangeResult<String> trino = call(HttpMethod.POST, base, alice(), "{\"name\":\"t\",\"type\":\"trino\",\"data_warehouse_id\":\""
                + this.warehouse.getId() + "\"}");
        assertThat(trino.getStatus().value()).isEqualTo(400);
    }
}
