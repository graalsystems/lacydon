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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Comptes de service et fournisseurs d'identité (2026-10-05, dette MOYENNE du balayage des lectures) : tout
 * membre les lisait. Désormais une identité se lit par qui peut la lire, l'utiliser ou la modifier (un droit
 * porté par le locataire vaut pour toutes) ; un fournisseur d'identité à /tenant/admin ou
 * /identity-provider/read. Sinon : absente de la liste, 404 à l'unité.
 */
class IdentitiesReadContextTest extends FullContextTest {

    static final MediaType IDENTITY = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity+json");
    static final MediaType PROVIDER = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity-provider+json");
    static final String IDP = "bal-idp";

    private final String caroleUsesTheIdentity = "ra-carole-" + UUID.randomUUID();
    private final String otherIdentity = "id-autre-" + UUID.randomUUID();

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        assertThat(RealResources.seed()).as("fixtures").isEmpty();
        FullContext.sql("insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) values "
                + "('" + this.otherIdentity + "', '" + FullContext.TENANT_A + "', 'internal', 'autre', 'autre', null, now(), now(), '{}', '{}', false)");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_iam.role_assignment where id = '" + this.caroleUsesTheIdentity + "'");
        FullContext.sql("delete from s_iam.identity where id = '" + this.otherIdentity + "'");
    }

    @AfterAll
    static void purge() throws Exception {
        assertThat(RealResources.purge()).as("lignes du balayage non retirées").isEmpty();
    }

    private EntityExchangeResult<String> get(String subject, String uri, MediaType accept) {
        return this.client.get().uri(uri).accept(accept)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("sans affectation : aucune identité ni aucun fournisseur d'identité, 404 à l'unité")
    void aMemberWithoutRightReadsNothing() {
        EntityExchangeResult<String> identities = get("sub-c", "/api/v1/identities", IDENTITY);
        assertThat(identities.getStatus().value()).as(identities.getResponseBody()).isEqualTo(200);
        assertThat(identities.getResponseBody()).doesNotContain(FullContext.IDENTITY_A).doesNotContain(this.otherIdentity);
        assertThat(get("sub-c", "/api/v1/identities/" + FullContext.IDENTITY_A, IDENTITY).getStatus().value()).isEqualTo(404);

        EntityExchangeResult<String> providers = get("sub-c", "/api/v1/identity-providers", PROVIDER);
        assertThat(providers.getStatus().value()).as(providers.getResponseBody()).isEqualTo(200);
        assertThat(providers.getResponseBody()).doesNotContain(IDP);
        assertThat(get("sub-c", "/api/v1/identity-providers/" + IDP, PROVIDER).getStatus().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("qui peut UTILISER une identité (Identity User) la voit, elle seule")
    void anIdentityUserSeesThatIdentity() {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('" + this.caroleUsesTheIdentity + "', '" + FullContext.TENANT_A + "', '0000-0000-0000-0051', 'c7-user-c', 'user', '"
                + FullContext.IDENTITY_A + "', 'identity', now(), now())");
        EntityExchangeResult<String> identities = get("sub-c", "/api/v1/identities", IDENTITY);
        assertThat(identities.getResponseBody()).contains(FullContext.IDENTITY_A).doesNotContain(this.otherIdentity);
        assertThat(get("sub-c", "/api/v1/identities/" + FullContext.IDENTITY_A, IDENTITY).getStatus().value()).isEqualTo(200);
        assertThat(get("sub-c", "/api/v1/identity-providers/" + IDP, PROVIDER).getStatus().value()).as("pas les fournisseurs").isEqualTo(404);
    }

    @Test
    @DisplayName("le Tenant Administrator lit toutes les identités et tous les fournisseurs d'identité")
    void theTenantAdministratorReadsAll() {
        EntityExchangeResult<String> identities = get("sub-a", "/api/v1/identities", IDENTITY);
        assertThat(identities.getResponseBody()).contains(FullContext.IDENTITY_A).contains(this.otherIdentity);
        assertThat(get("sub-a", "/api/v1/identities/" + FullContext.IDENTITY_A, IDENTITY).getStatus().value()).isEqualTo(200);
        EntityExchangeResult<String> providers = get("sub-a", "/api/v1/identity-providers", PROVIDER);
        assertThat(providers.getResponseBody()).contains(IDP);
        EntityExchangeResult<String> one = get("sub-a", "/api/v1/identity-providers/" + IDP, PROVIDER);
        assertThat(one.getStatus().value()).as(one.getResponseBody()).isEqualTo(200);
        assertThat(one.getResponseBody()).as("secret en écriture seule").doesNotContain("secret-de-balayage");
    }
}
