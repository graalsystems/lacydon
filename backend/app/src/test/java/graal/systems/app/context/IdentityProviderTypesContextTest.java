package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F8.8 (2026-10-10) on the real context: {@code POST /identity-providers} refuses with an explicit 400
 * {@code IDENTITY_PROVIDER_INVALID} a provider incomplete for its type (SAML without URL,
 * LDAP without base or ldap:// URL, unknown configuration key) BEFORE any call to Keycloak, and AFTER the
 * permission: without {@code /identity-provider/create}, 403 — whatever the body. The real creation in a
 * real Keycloak is proven by {@code KeycloakFederationLiveTest}.
 */
class IdentityProviderTypesContextTest extends FullContextTest {

    static final MediaType IDP = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity-provider+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private EntityExchangeResult<String> create(String subject, String body) {
        return this.client.post().uri("/api/v1/identity-providers").accept(IDP).contentType(IDP)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .header("X-Tenant", FullContext.TENANT_A)
                .bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("a provider incomplete for its type: 400 IDENTITY_PROVIDER_INVALID naming what is missing, nothing written")
    void incompleteProvidersAreRefused() {
        String[][] cases = {
                {"{\"name\":\"t-saml\",\"type\":\"saml\"}", "metadata_url"},
                {"{\"name\":\"t-ldap\",\"type\":\"ldap\",\"metadata\":{\"connection_url\":\"ldap://directory\"}}", "users_dn"},
                {"{\"name\":\"t-ldap\",\"type\":\"ldap\",\"metadata\":{\"connection_url\":\"http://directory\",\"users_dn\":\"ou=p\"}}", "ldap or ldaps"},
                {"{\"name\":\"t-saml\",\"type\":\"saml\",\"metadata\":{\"metadata_url\":\"https://idp.example/md\",\"sso\":\"x\"}}", "unknown metadata key sso"},
                {"{\"name\":\"t-oidc\",\"type\":\"oidc\",\"client_id\":\"c\",\"client_secret\":\"s\"}", "discovery_url"},
                {"{\"name\":\"t-x\",\"type\":\"kerberos\"}", "unsupported type"},
        };
        for (String[] c : cases) {
            EntityExchangeResult<String> result = create("sub-a", c[0]);
            assertThat(result.getStatus().value()).as("%s → %s", c[0], result.getResponseBody()).isEqualTo(400);
            assertThat(result.getResponseBody()).contains("IDENTITY_PROVIDER_INVALID").contains(c[1]);
        }
        assertThat(FullContext.queryString("select count(*) from s_iam.identity_provider where name like 't-%'")).isEqualTo("0");
    }

    @Test
    @DisplayName("without the permission: 403, even for an invalid body (the permission comes first)")
    void theRightComesFirst() {
        EntityExchangeResult<String> result = create("sub-c", "{\"name\":\"t-saml\",\"type\":\"saml\"}");
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(403);
    }
}
