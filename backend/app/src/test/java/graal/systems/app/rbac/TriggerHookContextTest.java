// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.rbac;

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le webhook d'un déclencheur (registre F3.11, ADR 0046) dans le VRAI contexte, à travers la VRAIE
 * chaîne de sécurité : un Tenant Administrator crée le déclencheur par l'API (le secret n'est rendu
 * qu'une fois, jamais relu), puis un appelant SANS jeton l'appelle — signé : 202 et l'événement au
 * journal ; mal signé ou périmé : 401 ; rejoué : 200 sans nouveau run. Une utilisatrice sans
 * affectation ne crée rien (403) et ne lit pas le déclencheur (404).
 */
class TriggerHookContextTest extends FullContextTest {

    private final ObjectMapper json = new ObjectMapper();
    private final String marker = "hook-" + UUID.randomUUID();

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        RealResources.reseed();
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.run_trigger where name like 'hook-%'");
    }

    private String alice() {
        return "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private String carole() {
        return "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    static String sign(String secret, String ts, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + ".").getBytes(StandardCharsets.UTF_8));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    private EntityExchangeResult<String> create(String authorization) {
        String body = "{\"name\":\"" + this.marker + "\",\"type\":\"webhook\",\"target_kind\":\"job\",\"target_id\":\"bal-job\","
                + "\"infrastructure_id\":\"bal-infrastructure\"}";
        return this.client.post().uri("/api/v1/projects/c7-projet-a/triggers")
                .header(HttpHeaders.AUTHORIZATION, authorization).header("X-Tenant", FullContext.TENANT_A)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> hook(String id, String ts, String signature, String delivery, byte[] body) {
        var request = this.client.post().uri("/api/v1/triggers/" + id + "/hooks")
                .header("X-Graal-Timestamp", ts).header("X-Graal-Signature", signature);
        if (delivery != null) {
            request = request.header("X-Graal-Delivery", delivery);
        }
        return request.contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("créé par l'API (secret rendu une fois), appelé SANS jeton : signé → 202 ; mal signé, périmé, inconnu → 401 ; rejoué → 200")
    void signedHook() throws Exception {
        EntityExchangeResult<String> created = create(alice());
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        JsonNode trigger = this.json.readTree(created.getResponseBody());
        String id = trigger.get("id").asString();
        String secret = trigger.get("secret").asString();
        assertThat(secret).hasSize(64);
        assertThat(created.getResponseHeaders().getLocation()).hasToString(
                created.getResponseHeaders().getLocation().getScheme() + "://" + created.getResponseHeaders().getLocation().getAuthority()
                        + "/api/v1/triggers/" + id);
        assertThat(FullContext.queryString("select secret from s_system.run_trigger where id = '" + id + "'"))
                .as("scellé en base").startsWith("enc:v2:").doesNotContain(secret);

        EntityExchangeResult<String> read = this.client.get().uri("/api/v1/triggers/" + id)
                .header(HttpHeaders.AUTHORIZATION, alice()).header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectBody(String.class).returnResult();
        assertThat(read.getStatus().value()).isEqualTo(200);
        assertThat(this.json.readTree(read.getResponseBody()).has("secret")).as("jamais relu").isFalse();

        byte[] body = "{\"ref\":\"main\"}".getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(Instant.now().getEpochSecond());
        EntityExchangeResult<String> ok = hook(id, ts, sign(secret, ts, body), "d-1", body);
        assertThat(ok.getStatus().value()).as(ok.getResponseBody()).isEqualTo(202);
        assertThat(this.json.readTree(ok.getResponseBody()).get("event_key").asString()).isEqualTo("hook:d-1");

        assertThat(hook(id, ts, sign(secret, ts, body), "d-1", body).getStatus().value()).as("rejoué").isEqualTo(200);

        String old = String.valueOf(Instant.now().minusSeconds(900).getEpochSecond());
        assertThat(hook(id, ts, sign("faux", ts, body), null, body).getStatus().value()).isEqualTo(401);
        assertThat(hook(id, old, sign(secret, old, body), null, body).getStatus().value()).isEqualTo(401);
        assertThat(hook("inconnu", ts, sign(secret, ts, body), null, body).getStatus().value()).isEqualTo(401);

        EntityExchangeResult<String> events = this.client.get().uri("/api/v1/triggers/" + id + "/events")
                .header(HttpHeaders.AUTHORIZATION, alice()).header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectBody(String.class).returnResult();
        assertThat(events.getStatus().value()).isEqualTo(200);
        assertThat(this.json.readTree(events.getResponseBody())).hasSize(1);
    }

    @Test
    @DisplayName("une utilisatrice du locataire SANS affectation ne crée pas de déclencheur (403) et n'en lit aucun (404)")
    void withoutRight() throws Exception {
        assertThat(create(carole()).getStatus().value()).isEqualTo(403);
        String id = this.json.readTree(create(alice()).getResponseBody()).get("id").asString();
        assertThat(this.client.get().uri("/api/v1/triggers/" + id)
                .header(HttpHeaders.AUTHORIZATION, carole()).header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectBody(String.class).returnResult().getStatus().value()).isEqualTo(404);
    }
}
