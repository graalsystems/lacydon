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
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import static org.assertj.core.api.Assertions.assertThat;

/** A provider declared in the deployment is changed there, never through the API (ADR 0129). */
@TestPropertySource(properties = {
        "graal.iam.declared-identity-providers=["
                + "{\"tenant\":\"dp-tenant\",\"name\":\"Declared SSO\",\"type\":\"oidc\","
                + "\"clientId\":\"c\",\"discoveryUrl\":\"https://sso.example/.well-known/openid-configuration\"},"
                + "{\"tenant\":\"dp-tenant\",\"name\":\"Not created yet\",\"type\":\"oidc\","
                + "\"clientId\":\"c\",\"discoveryUrl\":\"https://sso.example/.well-known/openid-configuration\"},"
                + "{\"tenant\":\"dp-tenant\",\"name\":\"Of another type\",\"type\":\"keycloak-oidc\","
                + "\"clientId\":\"c\",\"discoveryUrl\":\"https://sso.example/.well-known/openid-configuration\"}]",
        "graal.iam.declared-identity-providers-interval=PT0S"})
class DeclaredIdentityProviderApiContextTest extends FullContextTest {

    static final String TENANT = "dp-tenant";
    static final String REALM = "dp-realm";
    static final MediaType PROVIDER = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity-provider+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    @BeforeEach
    void seed() {
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "('" + TENANT + "', 'standard', 'Tenant Declared', '" + REALM + "', 'free', 'dp@graal.test', 'D', '{}', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('dp-admin', '" + TENANT + "', 'sub-dp-admin', 'dp-admin', '***************', 'dp-admin@graal.test', "
                        + "false, now(), now()) on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, "
                        + "created, updated) values ('ra-dp-admin', '" + TENANT + "', '0000-0000-0000-0001', 'dp-admin', 'user', '"
                        + TENANT + "', 'tenant', now(), now()) on conflict do nothing");
        provider("dp-declared", "Declared SSO");
        provider("dp-other", "By hand");
    }

    private static void provider(String id, String name) {
        provider(id, "oidc", name);
    }

    private static void provider(String id, String type, String name) {
        FullContext.sql("insert into s_iam.identity_provider(id, tenant_id, type, name, description, client_id, client_secret, "
                + "created, updated, metadata) values ('" + id + "', '" + TENANT + "', '" + type + "', '" + name + "', 'd', 'c', 's', now(), "
                + "now(), '{\"discovery_url\":\"https://sso.example/.well-known/openid-configuration\"}') on conflict do nothing");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String id, String patch) {
        var spec = this.client.method(method).uri("/api/v1/identity-providers/" + id).accept(PROVIDER)
                .header("X-Tenant", TENANT)
                .header("Authorization", "Bearer " + FullContext.userToken(REALM, "sub-dp-admin"));
        var sent = patch == null ? spec : spec.contentType(PATCH).bodyValue(patch);
        return sent.exchange().expectBody(String.class).returnResult();
    }

    private static String replace(String path, String value) {
        return "[{\"op\":\"replace\",\"path\":\"/" + path + "\",\"value\":\"" + value + "\"}]";
    }

    private static void declared(EntityExchangeResult<String> result) {
        assertThat(result.getStatus().value()).as(result.getResponseBody()).isEqualTo(409);
        assertThat(result.getResponseBody()).contains("IDENTITY_PROVIDER_DECLARED", "api.declaredIdentityProviders");
    }

    private static String name(String id) {
        return FullContext.queryString("select name from s_iam.identity_provider where id = '" + id + "'");
    }

    @Test
    @DisplayName("the Tenant Administrator neither changes nor deletes it, nor takes its name")
    void refused() {
        declared(call(HttpMethod.PATCH, "dp-declared", replace("description", "mine")));
        declared(call(HttpMethod.DELETE, "dp-declared", null));
        declared(call(HttpMethod.PATCH, "dp-other", replace("name", "Declared SSO")));
        assertThat(name("dp-declared")).isEqualTo("Declared SSO");
        assertThat(name("dp-other")).isEqualTo("By hand");
    }

    @Test
    @DisplayName("a declared name that no provider bears yet is not taken either")
    void aFreeDeclaredName() {
        declared(this.client.post().uri("/api/v1/identity-providers").accept(PROVIDER).contentType(PROVIDER)
                .header("X-Tenant", TENANT)
                .header("Authorization", "Bearer " + FullContext.userToken(REALM, "sub-dp-admin"))
                .bodyValue("{\"type\":\"oidc\",\"name\":\"Not created yet\",\"client_id\":\"c\",\"client_secret\":\"xxxxxxxx\","
                        + "\"metadata\":{\"discovery_url\":\"https://sso.example/.well-known/openid-configuration\"}}")
                .exchange().expectBody(String.class).returnResult());
        declared(call(HttpMethod.PATCH, "dp-other", replace("name", "Not created yet")));
        assertThat(name("dp-other")).isEqualTo("By hand");
    }

    @Test
    @DisplayName("what stands in the way of the reconciler can be deleted: another type, or two providers of one name")
    void whatBlocksTheReconcilerIsDeleted() {
        provider("dp-other-type", "Of another type");
        declared(call(HttpMethod.PATCH, "dp-other-type", replace("description", "mine")));
        goesToKeycloak(call(HttpMethod.DELETE, "dp-other-type", null));

        declared(call(HttpMethod.DELETE, "dp-declared", null));
        try {
            // beside one of another type, the declared one is still the one to keep
            provider("dp-homonym-saml", "saml", "Declared SSO");
            goesToKeycloak(call(HttpMethod.DELETE, "dp-homonym-saml", null));
            declared(call(HttpMethod.DELETE, "dp-declared", null));

            provider("dp-homonym", "Declared SSO");
            goesToKeycloak(call(HttpMethod.DELETE, "dp-homonym", null));
            goesToKeycloak(call(HttpMethod.DELETE, "dp-declared", null));
        } finally {
            FullContext.sql("delete from s_iam.identity_provider where id in ('dp-homonym', 'dp-homonym-saml', 'dp-other-type')");
        }
        declared(call(HttpMethod.DELETE, "dp-declared", null));
    }

    /** Allowed: there is no Keycloak in this test, and the deletion fails there. */
    private static void goesToKeycloak(EntityExchangeResult<String> result) {
        assertThat(result.getResponseBody()).contains("IDENTITY_PROVIDER_DELETION_FAILED");
    }

    @Test
    @DisplayName("a provider made by hand stays editable, and a PATCH of its id does not reach the declared one")
    void othersStayEditable() {
        assertThat(call(HttpMethod.PATCH, "dp-other", replace("description", "mine")).getStatus().value()).isEqualTo(200);
        call(HttpMethod.PATCH, "dp-other", replace("id", "dp-declared"));
        assertThat(FullContext.queryString("select description from s_iam.identity_provider where id = 'dp-declared'")).isEqualTo("d");
    }
}
