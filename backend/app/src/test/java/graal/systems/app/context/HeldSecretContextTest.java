package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Secret;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La clé racine d'un KDC géré (ADR 0114, KG1) est TENUE par la plateforme : qui la lit fabrique n'importe quel ticket
 * du realm. Avant (2026-11-08), {@code /secret/read} suffisait à l'obtenir en la citant dans les secrets d'un job
 * ({@code unseal.properties}), et {@code /secret/edit} ou {@code /secret/delete} cassaient le KDC. Désormais, même pour
 * un Tenant Administrator : 400 {@code SECRET_HELD}, rien n'est écrit ni retiré ; seul le gestionnaire du KDC l'ouvre.
 */
class HeldSecretContextTest extends FullContextTest {

    static final MediaType SECRET = MediaType.parseMediaType("application/vnd.graal.systems.v1.secret+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    private final String held = "held-" + UUID.randomUUID();
    private final String plain = "plain-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String a = FullContext.TENANT_A;
        FullContext.sql(
                "insert into s_system.secret(id, tenant_id, name, data, created, updated, labels) values "
                        + "('" + this.held + "', '" + a + "', 'Root key of the managed Kerberos KDC', 'cle-racine', now(), now(), '{\"kerberos_kdc\":\"kdc-1\"}'), "
                        + "('" + this.plain + "', '" + a + "', 'ordinaire', 'valeur', now(), now(), '{}')");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.secret where id in ('" + this.held + "', '" + this.plain + "')",
                "delete from s_system.secret where tenant_id = '" + FullContext.TENANT_A + "' and name = 'usurpe'");
    }

    private String admin() {
        return "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private String stored(String id) {
        return FullContext.queryString("select data from s_system.secret where id = '" + id + "'");
    }

    private Tenant tenant() {
        Tenant t = new Tenant();
        t.setId(FullContext.TENANT_A);
        return t;
    }

    @Test
    @DisplayName("PATCH de la valeur ou des labels : 400 SECRET_HELD, rien d'écrit")
    void itIsNotPatched() {
        EntityExchangeResult<String> r = this.client.patch().uri("/api/v1/secrets/" + this.held).accept(SECRET).contentType(PATCH)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", admin())
                .bodyValue("[{\"op\":\"replace\",\"path\":\"/data\",\"value\":\"autre\"}]")
                .exchange().expectBody(String.class).returnResult();
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("SECRET_HELD");
        assertThat(stored(this.held)).isEqualTo("cle-racine");
    }

    @Test
    @DisplayName("DELETE : 400 SECRET_HELD, le secret reste")
    void itIsNotDeleted() {
        EntityExchangeResult<String> r = this.client.delete().uri("/api/v1/secrets/" + this.held).accept(SECRET)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", admin())
                .exchange().expectBody(String.class).returnResult();
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("SECRET_HELD");
        assertThat(stored(this.held)).isEqualTo("cle-racine");
    }

    @Test
    @DisplayName("GET : les métadonnées seulement, jamais la valeur")
    void itsMetadataIsListed() {
        EntityExchangeResult<String> r = this.client.get().uri("/api/v1/secrets/" + this.held).accept(SECRET)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", admin())
                .exchange().expectBody(String.class).returnResult();
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).contains(this.held).doesNotContain("cle-racine");
    }

    @Test
    @DisplayName("un secret ne se crée pas à la main avec le label réservé : 400 SECRET_HELD")
    void theLabelIsReserved() {
        EntityExchangeResult<String> r = this.client.post().uri("/api/v1/secrets").contentType(SECRET).accept(SECRET)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", admin())
                .bodyValue("{\"name\":\"usurpe\",\"data\":\"x\",\"labels\":{\"kerberos_kdc\":\"kdc-1\"}}")
                .exchange().expectBody(String.class).returnResult();
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("SECRET_HELD");
        assertThat(FullContext.queryString("select count(*) from s_system.secret where tenant_id = '" + FullContext.TENANT_A
                + "' and name = 'usurpe'")).isEqualTo("0");
    }

    @Test
    @DisplayName("cité par un job (unseal.properties) ou ouvert par un chemin ordinaire, même comme système : refusé ; le gestionnaire du KDC l'ouvre")
    void onlyTheKdcManagerOpensIt() {
        SecretManagerInputPort port = this.context.getBean(SecretManagerInputPort.class);
        Tenant tenant = tenant();
        StepVerifier.create(SystemAuthentications.runAsSystem(port.findSecretsByIds(tenant, List.of(this.plain, this.held)).collectList(),
                        tenant.getId(), null))
                .expectErrorSatisfies(e -> assertThat(e.getMessage()).contains("held by the platform"))
                .verify();
        StepVerifier.create(SystemAuthentications.runAsSystem(port.findSecretById(tenant, this.held), tenant.getId(), null))
                .expectErrorSatisfies(e -> assertThat(e.getMessage()).contains("held by the platform"))
                .verify();
        StepVerifier.create(port.internalOpenHeldSecret(tenant, this.held).map(Secret::getData))
                .expectNext("cle-racine")
                .verifyComplete();
        StepVerifier.create(port.internalOpenHeldSecret(tenant, this.plain)).verifyComplete();
    }
}
