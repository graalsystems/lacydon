package graal.systems.app.rbac;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /streams/{id}/inspect} dans le vrai contexte : le droit {@code /stream/read} d'abord (une
 * utilisatrice sans affectation : 403, avant même de lire le corps), un flux d'un autre locataire ou inconnu :
 * 404 sans oracle, un type que l'explorateur ne sert pas : 501 {@code feature_disabled}
 * ({@code stream.inspect.<type>}), un {@code limit} hors bornes : 400.
 */
class StreamInspectContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String STREAM = "si-stream-externe";

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_system.stream(id, tenant_id, created, name, description, owner, type, version, updated, metadata, labels, identity_id) values "
                + "('" + STREAM + "', '" + TENANT_A + "', now(), 'si-externe', 'si', 'c7-user-a', 'external', 'unknown', now(), '{}', '{}', '" + FullContext.IDENTITY_A + "') "
                + "on conflict do nothing");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.stream where id = '" + STREAM + "'");
    }

    private EntityExchangeResult<String> inspect(String realm, String subject, String tenant, String streamId, String body) {
        MediaType media = MediaType.parseMediaType("application/vnd.graal.systems.v1.stream-inspection+json");
        return this.client.post().uri("/api/v1/streams/" + streamId + "/inspect").accept(media).contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + FullContext.userToken(realm, subject)).header("X-Tenant", tenant)
                .bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    private static void assertStatus(EntityExchangeResult<String> result, int status) {
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(status);
    }

    @Test
    @DisplayName("sans /stream/read : 403, même avec un corps invalide (le droit passe avant la validation)")
    void rightBeforeBody() {
        assertStatus(inspect(FullContext.REALM_A, "sub-c", TENANT_A, STREAM, "{\"limit\":100000}"), 403);
        assertStatus(inspect(FullContext.REALM_A, "sub-c", TENANT_A, STREAM, "{}"), 403);
    }

    @Test
    @DisplayName("un flux inconnu, ou celui d'un autre locataire : 404 sans oracle")
    void unknownOrForeign() {
        assertStatus(inspect(FullContext.REALM_A, "sub-a", TENANT_A, "si-inconnu", "{}"), 404);
        assertStatus(inspect(FullContext.REALM_B, "sub-b", FullContext.TENANT_B, STREAM, "{}"), 404);
    }

    @Test
    @DisplayName("un flux externe sans options Kafka : 501 feature_disabled stream.inspect.external ; limit hors bornes : 400")
    void notServedAndBounds() {
        EntityExchangeResult<String> notServed = inspect(FullContext.REALM_A, "sub-a", TENANT_A, STREAM, "{}");
        assertStatus(notServed, 501);
        assertThat(notServed.getResponseBody()).contains("feature_disabled").contains("stream.inspect.external");
        assertStatus(inspect(FullContext.REALM_A, "sub-a", TENANT_A, STREAM, "{\"limit\":101}"), 400);
        assertStatus(inspect(FullContext.REALM_A, "sub-a", TENANT_A, STREAM, "{\"limit\":0}"), 400);
    }
}
