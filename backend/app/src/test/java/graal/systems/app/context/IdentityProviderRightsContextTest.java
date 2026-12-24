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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tenant Privileged holds {@code /identity/*} (the job and service identities), which says nothing about the tenant's
 * identity providers: those stay with the Tenant Administrator, on the seeded roles of the real database.
 */
class IdentityProviderRightsContextTest extends FullContextTest {

    static final String TENANT = "ip-tenant";
    static final String REALM = "ip-realm";
    static final MediaType PROVIDER = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity-provider+json");

    @BeforeEach
    void seed() {
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "('" + TENANT + "', 'standard', 'Tenant IdP', '" + REALM + "', 'free', 'ip@graal.test', 'IdP', '{}', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('ip-privileged', '" + TENANT + "', 'sub-ip-privileged', 'ip-privileged', '***************', "
                        + "'ip-privileged@graal.test', false, now(), now()) on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, "
                        + "created, updated) values ('ra-ip-privileged', '" + TENANT + "', '0000-0000-0000-0002', 'ip-privileged', 'user', '"
                        + TENANT + "', 'tenant', now(), now()) on conflict do nothing");
    }

    private int call(HttpMethod method, String uri, String body) {
        var spec = this.client.method(method).uri(uri).accept(PROVIDER)
                .header("X-Tenant", TENANT)
                .header("Authorization", "Bearer " + FullContext.userToken(REALM, "sub-ip-privileged"));
        var sent = body == null ? spec : spec.contentType(PROVIDER).bodyValue(body);
        return sent.exchange().expectBody(String.class).returnResult().getStatus().value();
    }

    @Test
    @DisplayName("Tenant Privileged neither declares nor deletes an identity provider")
    void privilegedDoesNotManageIdentityProviders() {
        // No type: without the permission check this is a 400, and nothing is sent to the identity server.
        assertThat(call(HttpMethod.POST, "/api/v1/identity-providers", "{\"name\":\"rogue\"}")).isEqualTo(403);
        assertThat(call(HttpMethod.DELETE, "/api/v1/identity-providers/ip-unknown", null)).isEqualTo(403);
    }
}
