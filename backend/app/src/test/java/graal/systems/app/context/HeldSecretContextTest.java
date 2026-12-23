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
 * The root key of a managed KDC (ADR 0114, KG1) is HELD by the platform: whoever reads it can forge any ticket
 * of the realm. Before (2026-11-08), {@code /secret/read} was enough to obtain it by naming it in the secrets of a job
 * ({@code unseal.properties}), and {@code /secret/edit} or {@code /secret/delete} broke the KDC. From now on, even for
 * a Tenant Administrator: 400 {@code SECRET_HELD}, nothing is written or removed; only the KDC manager opens it.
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
                        + "('" + this.held + "', '" + a + "', 'Root key of the managed Kerberos KDC', 'key-root', now(), now(), '{\"kerberos_kdc\":\"kdc-1\"}'), "
                        + "('" + this.plain + "', '" + a + "', 'ordinaire', 'value', now(), now(), '{}')");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.secret where id in ('" + this.held + "', '" + this.plain + "')",
                "delete from s_system.secret where tenant_id = '" + FullContext.TENANT_A + "' and name = 'forged'");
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
    @DisplayName("PATCH of the value or of the labels: 400 SECRET_HELD, nothing written")
    void itIsNotPatched() {
        EntityExchangeResult<String> r = this.client.patch().uri("/api/v1/secrets/" + this.held).accept(SECRET).contentType(PATCH)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", admin())
                .bodyValue("[{\"op\":\"replace\",\"path\":\"/data\",\"value\":\"other\"}]")
                .exchange().expectBody(String.class).returnResult();
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("SECRET_HELD");
        assertThat(stored(this.held)).isEqualTo("key-root");
    }

    @Test
    @DisplayName("DELETE: 400 SECRET_HELD, the secret remains")
    void itIsNotDeleted() {
        EntityExchangeResult<String> r = this.client.delete().uri("/api/v1/secrets/" + this.held).accept(SECRET)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", admin())
                .exchange().expectBody(String.class).returnResult();
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("SECRET_HELD");
        assertThat(stored(this.held)).isEqualTo("key-root");
    }

    @Test
    @DisplayName("GET: the metadata only, never the value")
    void itsMetadataIsListed() {
        EntityExchangeResult<String> r = this.client.get().uri("/api/v1/secrets/" + this.held).accept(SECRET)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", admin())
                .exchange().expectBody(String.class).returnResult();
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).contains(this.held).doesNotContain("key-root");
    }

    @Test
    @DisplayName("a secret is not created by hand with the reserved label: 400 SECRET_HELD")
    void theLabelIsReserved() {
        EntityExchangeResult<String> r = this.client.post().uri("/api/v1/secrets").contentType(SECRET).accept(SECRET)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", admin())
                .bodyValue("{\"name\":\"forged\",\"data\":\"x\",\"labels\":{\"kerberos_kdc\":\"kdc-1\"}}")
                .exchange().expectBody(String.class).returnResult();
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("SECRET_HELD");
        assertThat(FullContext.queryString("select count(*) from s_system.secret where tenant_id = '" + FullContext.TENANT_A
                + "' and name = 'forged'")).isEqualTo("0");
    }

    @Test
    @DisplayName("cited by a job (unseal.properties) or opened by an ordinary path, even as system: refused; the KDC manager opens it")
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
                .expectNext("key-root")
                .verifyComplete();
        StepVerifier.create(port.internalOpenHeldSecret(tenant, this.plain)).verifyComplete();
    }
}
