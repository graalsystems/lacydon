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
 * Le secret client d'un fournisseur d'identité (2026-10-04) : un PATCH l'EFFAÇAIT (écriture seule, il ne
 * survivait pas à l'aller-retour JSON), et il était stocké EN CLAIR. Désormais un PATCH qui ne le nomme pas le
 * garde, il est scellé (ADR 0015), et les lignes en clair d'avant sont scellées au démarrage.
 */
class IdentityProviderSecretContextTest extends FullContextTest {

    static final MediaType IDP = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity-provider+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    private final String idp = "idp-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_iam.identity_provider(id, tenant_id, type, name, client_id, client_secret, created, updated) values "
                + "('" + this.idp + "', '" + FullContext.TENANT_A + "', 'oidc', '" + this.idp + "', 'client', 'secret-en-clair', now(), now())");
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
    @DisplayName("au démarrage : une ligne en clair est scellée, s'ouvre sur la même valeur, et un second passage ne la touche plus")
    void plaintextIsSealedOnce() {
        IdentityProviderSecretSealing sealing = this.context.getBean(IdentityProviderSecretSealing.class);
        // L'état, pas le compte : le scellement lancé au démarrage du contexte est asynchrone et peut avoir
        // scellé la ligne avant cet appel (course mesurée le 2026-10-05) — l'appel rend alors 0, et c'est juste.
        sealing.sealPlaintextSecrets().block();
        String sealed = stored();
        assertThat(sealed).startsWith("enc:v2:").doesNotContain("secret-en-clair");
        assertThat(opened()).isEqualTo("secret-en-clair");

        sealing.sealPlaintextSecrets().block();
        assertThat(stored()).as("idempotent").isEqualTo(sealed);
    }

    @Test
    @DisplayName("un PATCH de la description garde le secret (scellé), au lieu de l'effacer")
    void aPatchKeepsTheSecret() {
        EntityExchangeResult<String> r = this.client.patch().uri("/api/v1/identity-providers/" + this.idp).accept(IDP).contentType(PATCH)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .bodyValue("[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"renommé\"}]")
                .exchange().expectBody(String.class).returnResult();
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).doesNotContain("secret-en-clair");
        assertThat(stored()).as("en base").startsWith("enc:v2:");
        assertThat(opened()).isEqualTo("secret-en-clair");
    }
}
