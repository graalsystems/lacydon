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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The PUBLIC lookup {@code GET /tenants/{id}?attribute=realm}, the one the sign-in page needs
 * before any session (2026-11-04).
 *
 * <p>It returned a {@code Map.of(...)}: a tenant without description ({@code s_tenant.tenant.description}
 * is nullable, and {@code POST /tenants} does not require it) made {@code Map.of} throw — 500 on that tenant's
 * sign-in page; and the order of fields changed from one startup to another (the iteration of
 * {@code Map.of} is deliberately random per JVM, noticed by comparing three startups of the same
 * image). From now on: an absence is not written (NON_EMPTY, ADR 0014), the order is that of the
 * {@code Tenant} schema of the contract.</p>
 */
class PublicTenantLookupContextTest extends FullContextTest {

    static final MediaType TENANT = MediaType.parseMediaType("application/vnd.graal.systems.v1.tenant+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private EntityExchangeResult<String> lookup(String tenantId) {
        return this.client.get().uri("/api/v1/tenants/" + tenantId + "?attribute=realm").accept(TENANT)
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("a tenant WITHOUT a description: 200, the key is absent (no 500 on the sign-in page)")
    void aTenantWithoutDescription() {
        // A tenant of its own: the harness one may already be in the TenantManager cache, which a
        // direct SQL write does not invalidate.
        String id = "lookup-without-description";
        FullContext.sql("insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) "
                + "values ('" + id + "', 'standard', 'Sans description', 'realm-without-description', 'free', "
                + "'s@graal.test', null, '{}', now(), now()) on conflict do nothing");
        try {
            EntityExchangeResult<String> result = lookup(id);
            assertThat(result.getStatus().value()).as(result.getResponseBody()).isEqualTo(200);
            assertThat(result.getResponseBody())
                    .isEqualTo("{\"id\":\"" + id + "\",\"name\":\"Sans description\",\"realm\":\"realm-without-description\"}");
        } finally {
            FullContext.sql("delete from s_tenant.tenant where id = '" + id + "'");
        }
    }

    @Test
    @DisplayName("the field order is that of the contract (id, name, realm, description), not random")
    void theFieldOrderIsStable() {
        String body = lookup(FullContext.TENANT_A).getResponseBody();
        assertThat(body).startsWith("{\"id\":");
        assertThat(body.indexOf("\"name\"")).isLessThan(body.indexOf("\"realm\""));
        assertThat(body.indexOf("\"realm\"")).isLessThan(body.indexOf("\"description\""));
    }
}
