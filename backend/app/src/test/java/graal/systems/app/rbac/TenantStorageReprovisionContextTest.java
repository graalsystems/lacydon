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
 * {@code POST /tenants/{id}/storage} (2026-10-03) : réservé à l'administrateur de la plateforme. Le
 * harnais n'a pas de stockage objet : la plateforme y reçoit le refus NOMMÉ de configuration, ce qui
 * prouve que la route, le droit et le domaine sont atteints ; l'idempotence est prouvée par les tests
 * des adaptateurs (CephTenantPlatformAdapterTests, MinioTenantPlatformAdapterTest).
 */
class TenantStorageReprovisionContextTest extends FullContextTest {

    static final MediaType TENANT = MediaType.parseMediaType("application/vnd.graal.systems.v1.tenant+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private EntityExchangeResult<String> post(String tenantId, String token, String xTenant) {
        return this.client.post().uri("/api/v1/tenants/" + tenantId + "/storage").accept(TENANT)
                .header("Authorization", "Bearer " + token).header("X-Tenant", xTenant)
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("un membre et un Tenant Administrator, même sur leur locataire : 403")
    void onlyThePlatform() {
        for (String subject : new String[]{"sub-c", "sub-a"}) {
            String token = FullContext.userToken(FullContext.REALM_A, subject);
            assertThat(post(FullContext.TENANT_A, token, FullContext.TENANT_A).getStatus().value()).as(subject + " sur A").isEqualTo(403);
            assertThat(post(FullContext.TENANT_B, token, FullContext.TENANT_A).getStatus().value()).as(subject + " sur B").isEqualTo(403);
        }
    }

    @Test
    @DisplayName("la plateforme : locataire inconnu 404 ; sans adaptateur de stockage, refus nommé (pas 500)")
    void thePlatformReachesTheDomain() {
        String admin = FullContext.platformAdminToken();
        assertThat(post("inconnu", admin, FullContext.ADMIN_TENANT).getStatus().value()).isEqualTo(404);
        EntityExchangeResult<String> a = post(FullContext.TENANT_A, admin, FullContext.ADMIN_TENANT);
        assertThat(a.getStatus().value()).as(a.getResponseBody()).isEqualTo(400);
        assertThat(a.getResponseBody()).contains("TENANT_CONFIGURATION_ERROR");
    }
}
