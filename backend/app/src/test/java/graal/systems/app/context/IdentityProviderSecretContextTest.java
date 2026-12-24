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
import graal.systems.iam.jdbc.IdentityProviderSecretSealing;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The client secret of an identity provider (2026-10-04): a PATCH ERASED it (write-only, it did not
 * survive the JSON round trip), and it was stored IN PLAIN TEXT. From now on a PATCH that does not name it
 * keeps it, it is sealed (ADR 0015), and the earlier plain-text rows are sealed at startup.
 */
class IdentityProviderSecretContextTest extends FullContextTest {

    static final MediaType IDP = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity-provider+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    private final String idp = "idp-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_iam.identity_provider(id, tenant_id, type, name, client_id, client_secret, created, updated) values "
                + "('" + this.idp + "', '" + FullContext.TENANT_A + "', 'oidc', '" + this.idp + "', 'client', 'clear-text-secret', now(), now())");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_iam.identity_provider where id = '" + this.idp + "'");
    }

    private String stored() {
        return FullContext.queryString("select client_secret from s_iam.identity_provider where id = '" + this.idp + "'");
    }

    private String opened() {
        Tenant tenant = new Tenant();
        tenant.setId(FullContext.TENANT_A);
        return this.context.getBean(graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter.class)
                .findIdentityProviderById(tenant, this.idp).block().getClientSecret();
    }

    @Test
    @DisplayName("at startup: a clear-text row is sealed, opens to the same value, and a second pass no longer touches it")
    void plaintextIsSealedOnce() {
        IdentityProviderSecretSealing sealing = this.context.getBean(IdentityProviderSecretSealing.class);
        // The state, not the count: the sealing started at context startup is asynchronous and may have
        // sealed the row before this call (race measured on 2026-10-05) — the call then returns 0, and that is correct.
        sealing.sealPlaintextSecrets().block();
        String sealed = stored();
        assertThat(sealed).startsWith("enc:v2:").doesNotContain("clear-text-secret");
        assertThat(opened()).isEqualTo("clear-text-secret");

        sealing.sealPlaintextSecrets().block();
        assertThat(stored()).as("idempotent").isEqualTo(sealed);
    }

    @Test
    @DisplayName("a PATCH of the description keeps the secret (sealed), instead of erasing it")
    void aPatchKeepsTheSecret() {
        EntityExchangeResult<String> r = this.client.patch().uri("/api/v1/identity-providers/" + this.idp).accept(IDP).contentType(PATCH)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .bodyValue("[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"renamed\"}]")
                .exchange().expectBody(String.class).returnResult();
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).doesNotContain("clear-text-secret");
        assertThat(stored()).as("en base").startsWith("enc:v2:");
        assertThat(opened()).isEqualTo("clear-text-secret");
    }
}
