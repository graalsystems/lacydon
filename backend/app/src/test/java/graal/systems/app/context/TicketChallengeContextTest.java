package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.support.domain.AltchaSettings;
import graal.systems.support.domain.ChallengeManager;
import graal.systems.support.adapter.ChallengeReplayAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-8 (2026-10-06), dans le VRAI contexte : l'ouverture d'un ticket sans compte passe par un défi
 * ALTCHA (à la place de Google reCAPTCHA). Le défi s'obtient sans jeton, se résout comme le fait le
 * widget, sert UNE fois — le registre est la table partagée {@code s_system.single_use}, donc une
 * seconde instance du vérificateur (une autre réplique) le refuse aussi —, et un ticket anonyme sans
 * défi est refusé. Un utilisateur authentifié n'en a pas besoin.
 */
class TicketChallengeContextTest extends FullContextTest {

    static final MediaType TICKET = MediaType.parseMediaType("application/vnd.graal.systems.v1.ticket+json");
    private final String marker = "altcha-" + UUID.randomUUID();
    private final ObjectMapper json = new ObjectMapper();

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_support.ticket where title like '" + this.marker + "%'");
    }

    private JsonNode challenge() {
        EntityExchangeResult<String> r = this.client.get().uri("/api/v1/tickets/challenge").exchange()
                .expectBody(String.class).returnResult();
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(r.getResponseHeaders().getCacheControl()).isEqualTo("no-store");
        return this.json.readTree(r.getResponseBody());
    }

    static String solve(JsonNode c) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        for (long n = 0; n <= c.get("maxnumber").asLong(); n++) {
            String hash = HexFormat.of().formatHex(sha.digest((c.get("salt").asString() + n).getBytes(StandardCharsets.UTF_8)));
            if (hash.equals(c.get("challenge").asString())) {
                String payload = "{\"algorithm\":\"SHA-256\",\"challenge\":\"" + hash + "\",\"number\":" + n + ",\"salt\":\""
                        + c.get("salt").asString() + "\",\"signature\":\"" + c.get("signature").asString() + "\",\"took\":5}";
                return Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
            }
        }
        throw new AssertionError("défi sans solution");
    }

    private EntityExchangeResult<String> create(String challenge, String authorization) {
        String body = "{\"title\":\"" + this.marker + "\",\"description\":\"Demande de démo\",\"details\":{\"type\":\"issue\"}}";
        var request = this.client.post()
                .uri(b -> {
                    b.path("/api/v1/tickets");
                    if (challenge != null) {
                        b.queryParam("challenge", "{c}");
                    }
                    return challenge != null ? b.build(challenge) : b.build();
                })
                .accept(TICKET).contentType(TICKET).header("X-Real-IP", "203.0.113.7");
        if (authorization != null) {
            request = request.header("Authorization", authorization).header("X-Tenant", FullContext.TENANT_A);
        }
        return request.bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("sans jeton : défi obtenu, résolu, ticket créé ; le même défi rejoué est refusé")
    void anAnonymousTicketNeedsASolvedChallengeOnce() throws Exception {
        String payload = solve(challenge());

        EntityExchangeResult<String> first = create(payload, null);
        assertThat(first.getStatus().value()).as(first.getResponseBody()).isEqualTo(201);

        EntityExchangeResult<String> replay = create(payload, null);
        assertThat(replay.getStatus().value()).as(replay.getResponseBody()).isEqualTo(400);
        assertThat(replay.getResponseBody()).contains("INVALID_CHALLENGE");
        assertThat(FullContext.queryString("select count(*) from s_support.ticket where title = '" + this.marker + "'")).isEqualTo("1");
    }

    @Test
    @DisplayName("sans jeton ni défi : 400 MISSING_PARAMETER ; défi forgé : 400 INVALID_CHALLENGE ; rien d'écrit")
    void anAnonymousTicketWithoutAValidChallengeIsRefused() throws Exception {
        EntityExchangeResult<String> none = create(null, null);
        assertThat(none.getStatus().value()).as(none.getResponseBody()).isEqualTo(400);
        assertThat(none.getResponseBody()).contains("MISSING_PARAMETER").contains("challenge");

        JsonNode c = challenge();
        String forged = Base64.getEncoder().encodeToString(("{\"algorithm\":\"SHA-256\",\"challenge\":\"" + c.get("challenge").asString()
                + "\",\"number\":1,\"salt\":\"" + c.get("salt").asString() + "\",\"signature\":\"" + "0".repeat(64) + "\"}").getBytes(StandardCharsets.UTF_8));
        EntityExchangeResult<String> bad = create(forged, null);
        assertThat(bad.getStatus().value()).as(bad.getResponseBody()).isEqualTo(400);
        assertThat(bad.getResponseBody()).contains("INVALID_CHALLENGE");
        assertThat(FullContext.queryString("select count(*) from s_support.ticket where title = '" + this.marker + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("deux répliques : un défi consommé par l'une est refusé par une autre instance du vérificateur (registre en base)")
    void aChallengeConsumedByOneReplicaIsRefusedByAnother() throws Exception {
        String payload = solve(challenge());
        assertThat(create(payload, null).getStatus().value()).isEqualTo(201);

        // Une SECONDE instance, comme sur une autre réplique : même clé, même registre partagé.
        AltchaSettings settings = this.context.getBean(AltchaSettings.class);
        ChallengeManager otherReplica = new ChallengeManager(settings, this.context.getBean(ChallengeReplayAdapter.class), Instant::now);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> otherReplica.processResponse(payload, null).block())
                .hasMessageContaining("INVALID_CHALLENGE");

        // Et un défi neuf, vérifié d'abord par l'autre instance, ne passe plus ensuite par l'API.
        String fresh = solve(challenge());
        assertThat(otherReplica.processResponse(fresh, null).block()).isTrue();
        EntityExchangeResult<String> again = create(fresh, null);
        assertThat(again.getStatus().value()).as(again.getResponseBody()).isEqualTo(400);
    }

    @Test
    @DisplayName("authentifié : pas de défi exigé pour un ticket ordinaire")
    void anAuthenticatedUserNeedsNoChallenge() {
        FullContext.seedTwoTenants();
        EntityExchangeResult<String> r = create(null, "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"));
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(201);
    }

    @Test
    @DisplayName("un jeton faux sur POST /tickets n'ouvre plus la porte de l'anonyme : 401 (il est vérifié)")
    void aForgedTokenIsNotAPassToSkipTheChallenge() {
        FullContext.seedTwoTenants();
        EntityExchangeResult<String> r = create(null, "Bearer pas-un-jeton");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(401);
        assertThat(FullContext.queryString("select count(*) from s_support.ticket where title = '" + this.marker + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("le défi est le format ALTCHA v1 que lit le widget, et ne coûte rien en base à l'émission")
    void theChallengeIsAltchaV1() {
        JsonNode c = challenge();
        java.util.List<String> fields = new java.util.ArrayList<>();
        c.properties().forEach(e -> fields.add(e.getKey()));
        assertThat(fields).containsExactlyInAnyOrder("algorithm", "challenge", "maxnumber", "salt", "signature");
        assertThat(c.get("algorithm").asString()).isEqualTo("SHA-256");
        assertThat(c.get("salt").asString()).matches("[0-9a-f]{24}\\?expires=\\d+");
    }
}
